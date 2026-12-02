package com.snowyghost.ovenlight

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.BadParcelableException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.net.URI
import android.security.keystore.KeyPermanentlyInvalidatedException
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.MessageDigest
import java.security.ProviderException
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

private const val COACH = "coach.tailabc123.ts.net"
private const val NOTES = "notes.tailabc123.ts.net"

/** This phone as the owner's node lists it, with [fields] ahead of the rest. */
private fun self(fields: String = "") = """"Self":{$fields"HostName":"phone","DNSName":"pixel-ab12.tailabc123.ts.net.","OS":"android","Online":true,"UserID":1},"""

/** Android's notifications as a test sets them: allowed, with every channel open but those [blocked]. */
internal class FakeNotices : Notices {
    override var enabled = true
    val blocked = mutableSetOf<String>()
    val made = mutableMapOf<String, String>()
    val posted = mutableListOf<Posted>()
    var onRemoveChannel: (String) -> Unit = {}

    data class Posted(val channel: String, val id: String, val shown: PushPresentation, val tap: String?, val node: String? = null)

    override fun allows(channel: String) = channel !in blocked

    override fun channels() = made.keys.toSet()

    override fun makeChannel(id: String, channel: PushChannel) {
        made[id] = channel.name
    }

    override fun removeChannel(id: String) {
        made.remove(id)
        onRemoveChannel(id)
    }

    override fun post(channel: String, id: String, shown: PushPresentation, tap: String?, node: String?) {
        posted += Posted(channel, id, shown, tap, node)
    }

    val removed = mutableListOf<String>()

    override fun removeShown(thread: String) {
        removed += thread
    }
}

/**
 * Firebase as a test sets it: never contacted, counting each start, refresh and deletion, and
 * giving installation IDs ([fid]). [gives]: whether a start gives its address in time.
 * [deletes]: whether a deletion goes through. [held]: the address a start gave, which each
 * later registration hands back until a deletion, or until a test replaces it as Google would.
 */
internal class FakeAddress(override var available: Boolean = true) : PushAddress {
    var started = 0
    var refreshed = 0
    var deleted = 0
    var gives = true
    var deletes = true
    var held: String? = null

    override suspend fun register(): String? {
        if (!available) return null
        held?.let {
            refreshed++
            return it
        }
        return fid(++started).takeIf { gives }?.also { held = it }
    }

    override suspend fun delete(): Boolean {
        deleted++
        // Unconfirmed or not, the next start makes a new one.
        held = null
        return deletes
    }

    companion object {
        /** The [n]th installation ID: 22 characters, as Firebase's are. */
        fun fid(n: Int) = "cZ3k8_Qb-9wXyT2mN4pR" + n.toString().padStart(2, '0')
    }
}

/**
 * Pilot Light's relay as a test sets it, for push grants: each request is kept in [calls], and
 * answered by [answer], [honest] by default, which takes each claim and brings its challenge
 * back to the phone through [challenge], as FCM would.
 */
internal class FakeRelay {
    class Call(val method: String, val path: String, val body: JsonObject)

    val calls = mutableListOf<Call>()
    var challenge: (String) -> Unit = {}
    /** Each call waits for it to complete before it's answered. */
    var hold: CompletableDeferred<Unit>? = null
    var answer: (Call) -> FetchResponse? = ::honest
    private var claims = 0

    val session: Send = { request ->
        val body = request.body?.let { json(okio.Buffer().also(it::writeTo).readUtf8()) } ?: JsonObject(emptyMap())
        val call = Call(request.method, request.url.encodedPath, body).also { calls += it }
        hold?.await()
        answer(call)
    }

    /** The body of each PUT, in order. */
    val puts: List<JsonObject> get() = calls.filter { it.method == "PUT" }.map { it.body }

    /** The relay as the contract has it: a claim's 202 and its challenge, a PUT's 200 with its seq, and a DELETE's 204. */
    fun honest(call: Call): FetchResponse = when {
        call.path == "/v1/phone/claim" -> FetchResponse(202, "{}".toByteArray()).also { challenge("c${++claims}") }
        call.method == "PUT" -> FetchResponse(200, """{"seq":${call.body["seq"]}}""".toByteArray())
        else -> FetchResponse(204)
    }
}

/**
 * A computer's connector as handlePush in connector/pilot.go answers a registration: `notifies`
 * while it has Pilot Light, and `push` worked out from the body as the connector does, with
 * `notifies && (reg.Alerts || sleepOn || reg.Wakes && copies)`. [copies]: its Keep Warm keeps
 * copies for this phone (keepsCopiesFor in connector/copies.go). [sleepOn]: the owner's Offline
 * Alert is on, which counts only for a body that takes it. Each body it took is in [bodies].
 */
internal class FakeConnector(var notifies: Boolean = true, private val copies: Boolean = false, private val sleepOn: Boolean = false) {
    val bodies = mutableListOf<JsonObject>()

    val session: () -> Send = {
        { request ->
            val body = json(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()).also { bodies += it }
            fun says(field: String) = body[field] == JsonPrimitive(true)
            val push = notifies && (says("alerts") || says("sleep") && sleepOn || says("wakes") && copies)
            FetchResponse(200, """{"push":$push,"notifies":$notifies}""".toByteArray())
        }
    }
}

/** Pilot Light's push keys and registrations, as `PushTests.swift` has them, with Firebase's address for the APNs token. */
class PushTests {
    @get:Rule
    val temp = TemporaryFolder()

    private val sealing = FakeSealing()
    private val keys by lazy { PushKeys(File(temp.root, "push-keys.json"), KeySeal.random(), sealing) }
    private val notices = FakeNotices()

    private fun registration(
        preferences: KeyValueStore = MemoryStore(),
        address: PushAddress = FakeAddress(),
        apps: () -> List<WebApp> = { emptyList() },
        readInFull: () -> Boolean = { true },
        sdk: Int = 0,
    ): PushRegistration {
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        return PushRegistration(keys, preferences, nodes, CoroutineScope(Dispatchers.Unconfined), notices, address, apps, readInFull, io = Dispatchers.Unconfined, sdk = sdk)
    }

    @Test
    fun testTheBody() {
        val fid = FakeAddress.fid(1)
        val body = PushRegistration.body("k", fid to "g", alerts = false, sleep = true)
        fun to(field: String, value: String) = JsonObject(mapOf("fcm" to JsonObject(mapOf(field to JsonPrimitive(value)))))
        assertEquals(
            JsonObject(
                mapOf(
                    "key" to JsonPrimitive("k"), "to" to to("fid", fid), "grant" to JsonPrimitive("g"), "alerts" to JsonPrimitive(false),
                    "wakes" to JsonPrimitive(true), "sleep" to JsonPrimitive(true),
                ),
            ),
            json(body),
        )
        assertEquals("the same registration, byte for byte", body, PushRegistration.body("k", fid to "g", alerts = false, sleep = true))
        // Older Play services give a registration token, and anything not shaped like an installation ID goes as one.
        val token = "dXNlcl90b2tlbg:APA91bH" + "x".repeat(140)
        for (address in listOf(token, fid + "a", fid.dropLast(1), fid.dropLast(1) + ":")) {
            assertEquals(address, to("token", address), json(PushRegistration.body("k", address to "g", alerts = true, sleep = true))["to"])
        }
        assertEquals(
            "no address, and copies still sealed to the key",
            JsonObject(mapOf("key" to JsonPrimitive("k"), "alerts" to JsonPrimitive(true), "wakes" to JsonPrimitive(true), "sleep" to JsonPrimitive(true))),
            json(PushRegistration.body("k", null, alerts = true, sleep = true)),
        )
        assertEquals(JsonObject(mapOf("key" to JsonPrimitive("k"), "remove" to JsonPrimitive(true))), json(PushRegistration.removal("k")))
    }

    /** A phone with no push address still registers its key, so its connector seals copies for it. */
    @Test
    fun testRegistersWithoutAToken() {
        val app = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val preferences = MemoryStore()
        val registration = registration(preferences)
        assertNull(registration.fcmAddress)
        val due = registration.due(app)
        val key = keys.key(app.host, owner = true, create = false)!!
        assertEquals(PushRegistration.body(keys.publicKey(key), null, alerts = true, sleep = true) to null, due)
        CopyMisses(preferences).note(CopyMisses.Kind.Old, app.host)
        assertEquals("and the copies missed since", CopyMisses.Counts(old = 1), registration(preferences).due(app)?.second)
    }

    /**
     * A connector without Pilot Light takes no copy misses, so its answer forgets what opens
     * counted against it, which its first registration after an update would book under one day.
     * One that refuses keeps them, and another computer's stay.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAConnectorWithoutPilotLightKeepsNoMisses() = runTest {
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        val preferences = MemoryStore()
        val push = PushRegistration(
            keys, preferences, nodes, backgroundScope, notices, FakeAddress(), { emptyList() }, io = StandardTestDispatcher(testScheduler),
        )
        val app = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val other = WebApp("Guide", URI("https://guide.example.ts.net/"), discovered = true)
        val misses = CopyMisses(preferences)
        for (host in listOf(app.host, other.host)) misses.note(CopyMisses.Kind.None, host)
        var answer = FetchResponse(503)
        val send: Send = { answer }
        push.registerIfDue(app) { send }
        runCurrent()
        assertEquals("a refusal keeps them", CopyMisses.Counts(none = 1), misses.counts(app.host))
        answer = FetchResponse(404, """{"error":"404 page not found","code":"not_found"}""".toByteArray())
        push.registerIfDue(app) { send }
        runCurrent()
        assertNull("a connector without Pilot Light", misses.counts(app.host))
        assertNotNull("another computer's misses stay", misses.counts(other.host))
    }

    @Test
    fun testPostingReadsTheConnectorsAnswer() = runTest {
        val body = PushRegistration.body("k", FakeAddress.fid(1) to "g", alerts = true, sleep = true)
        val notFound = """{"error":"404 page not found","code":"not_found"}""".toByteArray()
        for ((answer, want) in listOf(
            FetchResponse(200, "{}".toByteArray()) to PushRegistration.Outcome.Registered(push = false),
            FetchResponse(200, """{"push":true,"notifies":true}""".toByteArray()) to PushRegistration.Outcome.Registered(push = true, notifies = true),
            FetchResponse(200, """{"push":false,"notifies":true}""".toByteArray()) to PushRegistration.Outcome.Registered(push = false, notifies = true),
            FetchResponse(404, notFound) to PushRegistration.Outcome.Unsupported,
            FetchResponse(404) to PushRegistration.Outcome.Refused(404),
            FetchResponse(400) to PushRegistration.Outcome.Refused(400),
        )) {
            var posted: String? = null
            val outcome = PushRegistration.post(body, "chores.example.ts.net", send = { request ->
                assertEquals("https://chores.example.ts.net/__ovenlight/push", request.url.toString())
                posted = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                answer
            })
            assertEquals("answered ${answer.status}", want, outcome)
            assertEquals(body, posted)
        }
        assertNull("not reached", PushRegistration.post(body, "chores.example.ts.net", send = { null }))
    }

    /** Back from Android's settings, or told they changed, the registration publishes whether its notifications show. */
    @Test
    fun testNotificationsOffInSettingsIsPublished() {
        val registration = registration()
        assertTrue(registration.notificationsEnabled.value)
        notices.enabled = false
        registration.cameToFront()
        assertFalse("the screens that show it redraw", registration.notificationsEnabled.value)
        notices.enabled = true
        registration.registerAgain()
        assertTrue(registration.notificationsEnabled.value)
    }

    /** The sleep alert's channel turned off in Android's settings is published as notifications are, for the Pilot Light screen to name. */
    @Test
    fun testASleepAlertBlockedInSettingsIsPublished() {
        val registration = registration()
        assertTrue(registration.sleepAlertShows.value)
        notices.blocked += PushChannels.COMPUTERS
        registration.cameToFront()
        assertTrue(registration.notificationsEnabled.value)
        assertFalse("the screen says why the alert won't come", registration.sleepAlertShows.value)
        notices.blocked -= PushChannels.COMPUTERS
        registration.registerAgain()
        assertTrue(registration.sleepAlertShows.value)
    }

    @Test
    fun testEachAppGetsAKeyOfItsOwn() {
        assertNull("none made unasked", keys.key("chores.example.ts.net", owner = true, create = false))
        val chores = keys.key("Chores.Example.ts.net.", owner = true, create = true)!!
        assertArrayEquals("made once, under the normalized host", chores, keys.key("chores.example.ts.net", owner = true, create = true))
        val guide = keys.key("guide.other.ts.net", owner = false, create = true)!!
        assertFalse(guide.contentEquals(chores))
        assertEquals(32, Base64.getDecoder().decode(keys.publicKey(chores)).size)
        val all = keys.all().sortedBy { it.host }
        assertEquals(listOf("chores.example.ts.net", "guide.other.ts.net"), all.map { it.host })
        assertEquals(listOf(true, false), all.map { it.owner })
        keys.delete("chores.example.ts.net")
        assertEquals(listOf("guide.other.ts.net"), keys.all().map { it.host })
    }

    /** Keys of apps gone go at launch, and the owner's connector is told to forget this phone. */
    @Test
    fun testTheKeysOfAppsGoneAreSwept() = runTest {
        val preferences = MemoryStore()
        for ((host, owner) in listOf("chores.example.ts.net" to true, "gone.example.ts.net" to true, "guide.other.ts.net" to false, PushKeys.SELF_HOST to false)) {
            assertNotNull(keys.key(host, owner, create = true))
        }
        val gone = keys.key("gone.example.ts.net", owner = true, create = false)!!
        val kept = WebApp("Chores", URI("https://Chores.Example.ts.net./"))
        registration(preferences).sweep(keeping = listOf(kept), memberships = emptyList())
        assertEquals("the phone's own key, for Pilot Light's test, stays", setOf("chores.example.ts.net", PushKeys.SELF_HOST), keys.all().map { it.host }.toSet())
        val owed = json(preferences.getString(PushRegistration.PENDING_KEY)!!)
        assertEquals("a guest's network that's gone forgot this phone with it", setOf("gone.example.ts.net"), owed.keys)
        assertEquals("by the key the app had", PushRegistration.removal(keys.publicKey(gone)), owed.getValue("gone.example.ts.net").jsonObject.string("body"))
    }

    /** Android only: a removed app's key goes and its connector is owed the removal, unless another app at its host keeps the key. */
    @Test
    fun testARemovedAppsKeyGoesUnlessAnotherAppKeepsIt() = runTest {
        val preferences = MemoryStore()
        val push = registration(preferences)
        val app = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val key = keys.key(app.host, owner = true, create = true)!!
        push.forget(app, apps = listOf(app.copy(id = UUID.randomUUID())))
        assertNotNull("another app at the host keeps it", keys.key(app.host, owner = true, create = false))
        assertNull(preferences.getString(PushRegistration.PENDING_KEY))
        push.forget(app, apps = emptyList())
        assertNull(keys.key(app.host, owner = true, create = false))
        assertEquals(PushRegistration.removal(keys.publicKey(key)), json(preferences.getString(PushRegistration.PENDING_KEY)!!)
            .getValue("chores.example.ts.net").jsonObject.string("body"))
    }

    /**
     * A removal through the owner's node stays owed when a computer that took this phone's
     * registration answers without Pilot Light, as one rolled back to 1.1.3 does, until an
     * update brings Pilot Light back there.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARemovalAnsweredWithoutPilotLightStaysOwed() = runTest {
        val (push, owed, answer) = removalWithoutPilotLight(registeredFirst = true)
        assertNotNull("a rolled-back computer's answer dropped the removal", owed())
        answer(FetchResponse(200, "{}".toByteArray()))
        push.retryPending().joinAll()
        assertNull(owed())
    }

    /** Android only: a computer that never took this phone's registration, as one on 1.1.3, owes it no removal past its answer. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARemovalToAComputerThatNeverTookTheRegistrationEndsAtItsAnswer() = runTest {
        val (push, owed, _) = removalWithoutPilotLight(registeredFirst = false)
        assertNull("asked again at every look", owed())
        assertTrue("nothing left to send", push.retryPending().isEmpty())
    }

    /**
     * An owner app removed at a computer that answers it without Pilot Light: one that took its
     * registration first ([registeredFirst]), or one that made its key and was answered so.
     * Returns the registration, the removal owed, and what sets the computer's next answer.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.removalWithoutPilotLight(registeredFirst: Boolean): Triple<PushRegistration, () -> JsonElement?, (FetchResponse) -> Unit> {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = NodeManager(
            clients, MemoryStore(), MembershipStore(File(temp.root, "Ovenlight").apply { mkdirs() }), File(temp.root, "tailscale"),
            backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, {},
        )
        val push = PushRegistration(keys, preferences, nodes, backgroundScope, notices, FakeAddress(), { emptyList() }, io = StandardTestDispatcher(testScheduler))
        val app = WebApp("Coach", URI("https://coach.tailabc123.ts.net/"), discovered = true)
        var answer = FetchResponse(200, """{"notifies":true}""".toByteArray())
        val removals = mutableListOf<String>()
        clients.respond = { request ->
            okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8().takeIf { "remove" in it }?.let { removals += it }
            answer
        }
        clients.status[Membership.ownerID] = status("Running", self = """"Self":{"HostName":"phone","DNSName":"pixel-ab12.tailabc123.ts.net.","OS":"android","Online":true,"UserID":1},""")
        nodes.enableOwner()
        advanceTimeBy(100)
        if (registeredFirst) {
            val answered = CompletableDeferred<Unit>()
            push.onNotifies = { answered.complete(Unit) }
            push.registerIfDue(app, nodes.owner)
            answered.await()
        } else {
            keys.key(app.host, owner = true, create = true)!!
        }

        answer = FetchResponse(404, """{"error":"not found","code":"not_found"}""".toByteArray())
        push.forget(app, apps = emptyList()).joinAll()
        assertEquals("the removal went", 1, removals.size)
        return Triple(push, { preferences.getString(PushRegistration.PENDING_KEY)?.let { json(it)["coach.tailabc123.ts.net"] } }, { answer = it })
    }

    /**
     * Signing out tells each of the owner's computers to forget this phone, through the owner's
     * node before it logs out, since nothing could send it after.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testSigningOutTellsTheConnectors() = runTest {
        val (order, removal, owed) = signOut(answering = 200)
        assertEquals(listOf("https://coach.tailabc123.ts.net/__ovenlight/push $removal", "logout"), order)
        assertNull("nothing left owed", owed)
    }

    /**
     * A removal its connector answers `unknown_caller`, not knowing this phone's node yet, stays
     * owed, as one the connector failed does: that code is worth another try.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAnUnknownCallerRemovalStaysOwed() = runTest {
        val (_, _, owed) = signOut(answering = 403, body = """{"error":"unknown caller","code":"unknown_caller"}""")
        assertNotNull("the removal was dropped", owed)
        val (_, _, refused) = signOut(answering = 403, body = """{"error":"not invited","code":"not_invited"}""")
        assertNull("a refusal for good is the last", refused)
    }

    /** A removal its computer fails at Sign Out gets one try, and stays owed for a later sign-in. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testSigningOutTriesAFailingRemovalOnce() = runTest {
        val rig = ownerRig("coach.tailabc123.ts.net", "notes.tailabc123.ts.net")
        val (coach, notes) = rig.apps
        val posts = mutableMapOf<String, Int>()
        val registering = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        rig.clients.answering = { request ->
            val host = request.url.host
            posts[host] = (posts[host] ?: 0) + 1
            if (host == notes.host && posts[host] == 1) {
                registering.complete(Unit)
                answer.await()
            }
            FetchResponse(if (host == coach.host) 503 else 200, "{}".toByteArray())
        }
        // A look answering as the node logs out registers all again, which sends no removal a second time.
        rig.clients.onLogout = { rig.push.registerAll() }
        rig.push.registerIfDue(notes, rig.nodes.owner)
        registering.await()

        val signOut = launch { rig.nodes.disableOwner() }
        until("forgot both apps") { gone(coach) && gone(notes) }
        Thread.sleep(50)
        runCurrent()
        answer.complete(Unit)
        signOut.join()
        advanceTimeBy(100)
        assertEquals("the failing removal was tried once", 1, posts[coach.host])
        assertEquals("the other computer got its registration and its removal", 2, posts[notes.host])
        assertEquals("only the failing removal stays owed", setOf(coach.host), json(rig.preferences.getString(PushRegistration.PENDING_KEY)!!).keys)
    }

    /**
     * An owner app removed while a Sign Out waits on an asleep computer's removal gets its own
     * try, before the logout, and the awake computer gets its removal once.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAnAppRemovedDuringASignOutsWaitGetsItsTry() = runTest {
        val rig = ownerRig("coach.tailabc123.ts.net", "recipes.tailabc123.ts.net")
        val (coach, recipes) = rig.apps
        val gym = WebApp("Gym", URI("https://gym.tailabc123.ts.net/"), discovered = true)
        val order = mutableListOf<String>()
        val asleep = CompletableDeferred<Unit>()
        rig.clients.answering = { request ->
            order += request.url.host
            if (request.url.host == recipes.host) asleep.await()
            FetchResponse(200, "{}".toByteArray())
        }
        rig.clients.onLogout = { order += "logout" }
        val signOut = launch { rig.nodes.disableOwner() }
        until("asked the asleep computer") { recipes.host in order }
        keys.key(gym.host, owner = true, create = true)!!
        rig.push.forget(gym, apps = emptyList()).joinAll()
        signOut.join()
        assertTrue("the removed app's removal had no try before the logout", order.indexOf(gym.host) in 0 until order.indexOf("logout"))
        assertEquals(1, order.count { it == coach.host })
    }

    /**
     * A Reconnect during a Sign Out, while its removals wait, closes no node under them and
     * starts none, then or after.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAReconnectDuringASignOutWaitsForIt() = runTest {
        val rig = ownerRig("coach.tailabc123.ts.net")
        var removals = 0
        var closedUnderIt = false
        val answer = CompletableDeferred<Unit>()
        rig.clients.answering = { request ->
            if ("remove" in okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()) {
                removals += 1
                answer.await()
                closedUnderIt = rig.clients.nodes.first().closed
            }
            FetchResponse(200, "{}".toByteArray())
        }
        val signOut = launch { rig.nodes.disableOwner() }
        until("sent the removal") { removals == 1 }
        val restart = launch { rig.nodes.owner.restart() }
        advanceTimeBy(1_000)
        answer.complete(Unit)
        signOut.join()
        restart.join()
        advanceTimeBy(2_500)
        assertFalse("the Reconnect closed the node under the removal", closedUnderIt)
        assertEquals("the removal's one try", 1, removals)
        assertEquals("the Reconnect started a node", 1, rig.clients.nodes.size)
        assertFalse(rig.nodes.owner.isRunning)
    }

    /**
     * Signs out with one app found on the owner's computer, whose connector answers its removal
     * with [answering] and [body]: what was posted to it and when the node logged out, the
     * removal, and what's still owed there.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.signOut(answering: Int, body: String = "{}"): Triple<List<String>, String, JsonElement?> {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = NodeManager(
            clients, MemoryStore(), MembershipStore(File(temp.root, "Ovenlight").apply { mkdirs() }), File(temp.root, "tailscale"),
            backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, {},
        )
        val app = WebApp("Coach", URI("https://coach.tailabc123.ts.net/"), discovered = true)
        val push = PushRegistration(keys, preferences, nodes, backgroundScope, notices, FakeAddress(), { listOf(app) }, io = StandardTestDispatcher(testScheduler))
        val key = keys.key(app.host, owner = true, create = true)!!
        nodes.onOwnerSigningOut = { push.ownerSigningOut(listOf(app)) }
        val order = mutableListOf<String>()
        clients.respond = { request ->
            order += "${request.url} ${okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()}"
            FetchResponse(answering, body.toByteArray())
        }
        clients.onLogout = { order += "logout" }
        clients.status[Membership.ownerID] = status("Running", self = """"Self":{"HostName":"phone","DNSName":"pixel-ab12.tailabc123.ts.net.","OS":"android","Online":true,"UserID":1},""")
        nodes.enableOwner()
        advanceTimeBy(100)
        assertEquals(NodeState.Ready, nodes.owner.state.value)

        nodes.disableOwner()
        return Triple(order, PushRegistration.removal(keys.publicKey(key)), preferences.getString(PushRegistration.PENDING_KEY)?.let { json(it)["coach.tailabc123.ts.net"] })
    }

    /**
     * A registration still under way when Sign Out comes keeps its removal from going at once, so
     * the removal goes once the registration is answered, before the node logs out.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testSigningOutSendsTheRemovalAfterARegistrationUnderWay() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = NodeManager(
            clients, MemoryStore(), MembershipStore(File(temp.root, "Ovenlight").apply { mkdirs() }), File(temp.root, "tailscale"),
            backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, {},
        )
        val app = WebApp("Coach", URI("https://coach.tailabc123.ts.net/"), discovered = true)
        val push = PushRegistration(keys, preferences, nodes, backgroundScope, notices, FakeAddress(), { listOf(app) }, io = StandardTestDispatcher(testScheduler))
        val key = keys.key(app.host, owner = true, create = true)!!
        nodes.onOwnerSigningOut = { push.ownerSigningOut(listOf(app)) }
        val order = mutableListOf<String>()
        val reached = Channel<Unit>(Channel.UNLIMITED)
        val answer = CompletableDeferred<Unit>()
        clients.beforeAnswer = {
            reached.send(Unit)
            answer.await()
        }
        clients.respond = { request ->
            order += okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            FetchResponse(200, "{}".toByteArray())
        }
        clients.onLogout = { order += "logout" }
        clients.status[Membership.ownerID] = status("Running", self = """"Self":{"HostName":"phone","DNSName":"pixel-ab12.tailabc123.ts.net.","OS":"android","Online":true,"UserID":1},""")
        nodes.enableOwner()
        advanceTimeBy(100)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        push.registerIfDue(app, nodes.owner)
        reached.receive()

        val signOut = launch { nodes.disableOwner() }
        // The removal is made once the key's file is written off the main thread, so wait for that.
        while (keys.key(app.host, owner = true, create = false) != null) {
            runCurrent()
            Thread.sleep(5)
        }
        Thread.sleep(50)
        runCurrent()
        assertTrue("waiting for the registration", signOut.isActive)
        answer.complete(Unit)
        signOut.join()
        assertEquals(3, order.size)
        assertEquals(PushRegistration.removal(keys.publicKey(key)), order[1])
        assertEquals("logout", order[2])
        assertNull("nothing left owed", preferences.getString(PushRegistration.PENDING_KEY)?.let { json(it)["coach.tailabc123.ts.net"] })
    }

    private class OwnerRig(val clients: FakeClients, val preferences: MemoryStore, val nodes: NodeManager, val push: PushRegistration, val address: FakeAddress, val apps: List<WebApp>)

    /** The owner's node up with an app found at each of [hosts], each with a key, and Sign Out wired to tell their connectors. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.ownerRig(vararg hosts: String, removalsWait: Long = 20_000L, relay: FakeRelay? = null, keys: PushKeys = this@PushTests.keys): OwnerRig {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = NodeManager(
            clients, MemoryStore(), MembershipStore(File(temp.root, "Ovenlight").apply { mkdirs() }), File(temp.root, "tailscale"),
            backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, {},
        )
        val apps = hosts.map { WebApp(it.substringBefore('.'), URI("https://$it/"), discovered = true) }
        val address = FakeAddress()
        val push = PushRegistration(
            keys, preferences, nodes, backgroundScope, notices, address, { apps }, removalsWaitMillis = removalsWait, io = StandardTestDispatcher(testScheduler),
            relaySession = relay?.session ?: { null },
        )
        relay?.challenge = { backgroundScope.launch { push.answerClaim(it) } }
        apps.forEach { keys.key(it.host, owner = true, create = true)!! }
        nodes.onOwnerSigningOut = { push.ownerSigningOut(apps) }
        clients.status[Membership.ownerID] = status("Running", self = """"Self":{"HostName":"phone","DNSName":"pixel-ab12.tailabc123.ts.net.","OS":"android","Online":true,"UserID":1},""")
        nodes.enableOwner()
        advanceTimeBy(100)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        return OwnerRig(clients, preferences, nodes, push, address, apps)
    }

    private fun gone(app: WebApp) = keys.key(app.host, owner = true, create = false) == null

    /**
     * Sign Out gives each removal one try, all at once, inside one cap: a computer that never
     * answers holds the Sign Out to the cap and holds nothing else back, while another's
     * registration under way ends first and then its removal goes. The asleep one stays owed.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testSigningOutGivesUpOnAnAsleepComputerAtTheCap() = runTest {
        val rig = ownerRig("coach.tailabc123.ts.net", "notes.tailabc123.ts.net", removalsWait = 5_000)
        val (coach, notes) = rig.apps
        val order = mutableListOf<String>()
        val registering = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        var asleepTries = 0
        rig.clients.answering = { request ->
            if (request.url.host == coach.host) {
                if (order.isEmpty()) {
                    order += "registration"
                    registering.complete(Unit)
                    answer.await()
                } else {
                    order += "removal"
                }
                FetchResponse(200, "{}".toByteArray())
            } else {
                asleepTries++
                awaitCancellation()
            }
        }
        rig.clients.onLogout = { order += "logout" }
        rig.push.registerIfDue(coach, rig.nodes.owner)
        registering.await()

        val signOut = launch { rig.nodes.disableOwner() }
        until("forgot both apps") { gone(coach) && gone(notes) }
        Thread.sleep(50)
        runCurrent()
        answer.complete(Unit)
        until("sent the awake computer's removal") { "removal" in order }
        assertTrue("the asleep computer holds the Sign Out", signOut.isActive)
        advanceTimeBy(4_000)
        assertTrue(signOut.isActive)
        advanceTimeBy(1_500)
        signOut.join()
        assertEquals(listOf("registration", "removal", "logout"), order)
        assertEquals("one try", 1, asleepTries)
        val owed = json(rig.preferences.getString(PushRegistration.PENDING_KEY)!!)
        assertEquals("only the asleep computer's removal stays owed", setOf(notes.host), owed.keys)
    }

    /** A removal owed from before the tap, for an app no longer in the list, gets its try too. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testSigningOutSendsEveryOwnerRemovalOwed() = runTest {
        val rig = ownerRig("coach.tailabc123.ts.net")
        val earlier = "gym.tailabc123.ts.net"
        rig.preferences.putString(PushRegistration.PENDING_KEY, """{"$earlier":{"body":"{\"remove\":true}","since":${Instant.now().toEpochMilli()}}}""")
        val order = mutableListOf<String>()
        rig.clients.answering = { request ->
            order += request.url.host
            FetchResponse(200, "{}".toByteArray())
        }
        rig.clients.onLogout = { order += "logout" }
        rig.nodes.disableOwner()
        assertEquals(1, order.count { it == earlier })
        assertEquals("logout", order.last())
        assertNull("nothing left owed", rig.preferences.getString(PushRegistration.PENDING_KEY)?.let { json(it)[earlier] })
    }

    /**
     * A Sign Out the process died during, with the owner's node down: the launch that finishes it
     * brings the node up from its saved login and tells the computers through it, as a Sign Out
     * does, before the node logs out.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testALaunchFinishingASignOutBringsTheOwnersNodeUpFirst() = runTest {
        val clients = FakeClients()
        val nodePreferences = MemoryStore()
        val preferences = MemoryStore()
        val nodes = NodeManager(
            clients, nodePreferences, MembershipStore(File(temp.root, "Ovenlight").apply { mkdirs() }), File(temp.root, "tailscale"),
            backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, {},
        )
        val app = WebApp("Coach", URI("https://coach.tailabc123.ts.net/"), discovered = true)
        val push = PushRegistration(keys, preferences, nodes, backgroundScope, notices, FakeAddress(), { listOf(app) }, io = StandardTestDispatcher(testScheduler))
        val key = keys.key(app.host, owner = true, create = true)!!
        nodes.onOwnerSigningOut = { push.ownerSigningOut(listOf(app)) }
        val order = mutableListOf<String>()
        clients.respond = { request ->
            if (request.url.encodedPath == "/__ovenlight/push") order += okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            FetchResponse(200, "{}".toByteArray())
        }
        clients.onLogout = { order += "logout" }
        clients.status[Membership.ownerID] = status("Running", self = """"Self":{"HostName":"phone","DNSName":"pixel-ab12.tailabc123.ts.net.","OS":"android","Online":true,"UserID":1},""")
        // What the process left: the mark and the node's saved login, with no node up.
        File(nodes.stateDirectory(Membership.ownerID).apply { mkdirs() }, "tailscaled.state").writeText("""{"_machinekey":"bWs=","_profiles":"e30="}""")
        nodePreferences.putBoolean(NodeManager.SIGN_OUT_PENDING_KEY, true)
        assertFalse(nodes.owner.isRunning)

        nodes.finishSignOut()
        assertEquals("the computer wasn't told before the logout", listOf(PushRegistration.removal(keys.publicKey(key)), "logout"), order)
        assertNull("the removal is still owed", preferences.getString(PushRegistration.PENDING_KEY)?.let { json(it)[app.host] })
        assertFalse(nodePreferences.getBoolean(NodeManager.SIGN_OUT_PENDING_KEY))
    }

    /**
     * A Sign Out whose node is still coming up, as one started for a Sign Out finished at launch
     * is, waits for it within the removals' cap, and the removal goes once it's up.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testASignOutWaitsForTheOwnersNodeToComeUp() = runTest {
        val rig = ownerRig("coach.tailabc123.ts.net", removalsWait = 5_000)
        val order = mutableListOf<String>()
        rig.clients.answering = { request ->
            order += request.url.host
            FetchResponse(200, "{}".toByteArray())
        }
        rig.clients.onLogout = { order += "logout" }
        val running = rig.clients.status.getValue(Membership.ownerID)
        rig.clients.status[Membership.ownerID] = status("Starting")
        rig.nodes.owner.restart()
        advanceTimeBy(1_000)
        assertTrue(rig.nodes.owner.state.value.isBusy)

        val signOut = launch { rig.nodes.disableOwner() }
        advanceTimeBy(2_000)
        assertTrue("the Sign Out didn't wait for the node", signOut.isActive)
        rig.clients.status[Membership.ownerID] = running
        signOut.join()
        assertEquals(listOf("coach.tailabc123.ts.net", "logout"), order)
        assertNull("the removal is still owed", rig.preferences.getString(PushRegistration.PENDING_KEY)?.let { json(it)["coach.tailabc123.ts.net"] })
    }

    /** Android only: a registration that ends while a later app is forgotten, which the iPhone's forgets (they don't suspend) never allow, is followed by its removal all the same. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testSigningOutSendsTheRemovalAfterARegistrationEndedDuringALaterForget() = runTest {
        val rig = ownerRig("coach.tailabc123.ts.net", "notes.tailabc123.ts.net")
        val (coach, notes) = rig.apps
        val posts = mutableMapOf<String, Int>()
        val registering = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        rig.clients.answering = { request ->
            val host = request.url.host
            posts[host] = (posts[host] ?: 0) + 1
            if (host == coach.host && posts[host] == 1) {
                registering.complete(Unit)
                answer.await()
            }
            FetchResponse(200, "{}".toByteArray())
        }
        rig.push.registerIfDue(coach, rig.nodes.owner)
        registering.await()
        // Forgetting notes follows coach's: the registration ends there.
        notices.onRemoveChannel = { if (it == PushChannels.app(notes.host)) answer.complete(Unit) }
        rig.nodes.disableOwner()
        assertEquals("coach's registration and its removal", 2, posts[coach.host])
        assertEquals("notes' removal", 1, posts[notes.host])
        assertNull("nothing left owed", rig.preferences.getString(PushRegistration.PENDING_KEY)?.let { json(it)[coach.host] })
    }

    /** A removal on its way as Sign Out starts is its one try: Sign Out waits for it, and one its computer failed isn't sent again. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testSigningOutCountsARemovalUnderWayAsItsTry() = runTest {
        val rig = ownerRig("coach.tailabc123.ts.net")
        val coach = rig.apps.single()
        var posts = 0
        val onItsWay = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        rig.clients.answering = {
            posts++
            onItsWay.complete(Unit)
            answer.await()
            FetchResponse(503, "{}".toByteArray())
        }
        launch { rig.push.forget(coach, emptyList()) }
        until("the removal is on its way") { onItsWay.isCompleted }
        val signOut = launch { rig.nodes.disableOwner() }
        runCurrent()
        assertTrue("Sign Out didn't wait for the removal on its way", signOut.isActive)
        answer.complete(Unit)
        signOut.join()
        assertEquals("the removal was sent again", 1, posts)
        assertEquals("the removal isn't owed", setOf(coach.host), json(rig.preferences.getString(PushRegistration.PENDING_KEY)!!).keys)
    }

    /** Android only: a removal ending while the Sign Out forgets its apps, which the iPhone's forgets (they don't suspend) never allow, is still the slot's one try. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testSigningOutCountsARemovalEndingDuringItsForgetsAsItsTry() = runTest {
        val rig = ownerRig("coach.tailabc123.ts.net", "notes.tailabc123.ts.net")
        val (coach, notes) = rig.apps
        val posts = mutableMapOf<String, Int>()
        val onItsWay = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        rig.clients.answering = { request ->
            val host = request.url.host
            posts[host] = (posts[host] ?: 0) + 1
            if (host == coach.host) {
                onItsWay.complete(Unit)
                answer.await()
                FetchResponse(503, "{}".toByteArray())
            } else {
                FetchResponse(200, "{}".toByteArray())
            }
        }
        launch { rig.push.forget(coach, listOf(notes)) }
        until("the removal is on its way") { onItsWay.isCompleted }
        // The Sign Out forgets coach, then notes: the removal's computer answers during the first.
        notices.onRemoveChannel = { if (it == PushChannels.app(coach.host)) answer.complete(Unit) }
        rig.nodes.disableOwner()
        assertEquals("the removal was sent again", 1, posts[coach.host])
        assertEquals("notes' removal", 1, posts[notes.host])
    }

    /**
     * A registration answered after Sign Out forgot its app isn't taken: its host stays out of
     * what's wanted and what notifies, and Firebase doesn't start for it.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARegistrationAnsweredDuringASignOutIsNotTaken() = runTest {
        val rig = ownerRig("coach.tailabc123.ts.net")
        val coach = rig.apps.single()
        val registering = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        var asked = 0
        rig.clients.answering = { _ ->
            if (asked++ == 0) {
                registering.complete(Unit)
                answer.await()
                FetchResponse(200, """{"push":true,"notifies":true}""".toByteArray())
            } else {
                FetchResponse(200, "{}".toByteArray())
            }
        }
        rig.push.registerIfDue(coach, rig.nodes.owner)
        registering.await()

        val signOut = launch { rig.nodes.disableOwner() }
        until("forgot the app") { gone(coach) }
        Thread.sleep(50)
        runCurrent()
        answer.complete(Unit)
        signOut.join()
        assertEquals(2, asked)
        assertFalse(rig.preferences.getString(PushRegistration.WANTED_KEY).orEmpty().contains(coach.host))
        assertFalse(rig.preferences.getString(PushRegistration.NOTIFIES_KEY).orEmpty().contains(coach.host))
        assertEquals("Firebase didn't start for an app that is gone", 0, rig.address.started)
    }

    /**
     * Use My Own Computers tapped during a Sign Out turns owner mode on while the owner's node is
     * still about to log out: nothing registers through it until the Sign Out ends.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testATapDuringASignOutRegistersNothingThroughTheOldNode() = runTest {
        val rig = ownerRig("coach.tailabc123.ts.net")
        val app = rig.apps.single()
        var asked = false
        rig.clients.answering = { FetchResponse(200, "{}".toByteArray()) }
        rig.nodes.onOwnerSigningOut = {
            // The tap, then every way a registration starts, with the node still up.
            rig.nodes.enableOwner()
            rig.push.registerIfDue(app) { asked = true; null }
            rig.push.registerIfDue(app, rig.nodes.owner)
            rig.push.setOn(false, app)
            rig.push.setOn(true, app)
        }
        rig.nodes.disableOwner()
        // Read once the Sign Out is over.
        assertFalse("a registration asked the old node for a session", asked)
        assertTrue("nothing went through the node about to log out", rig.clients.requests.isEmpty())
    }

    /** A removed app's missed copies go with its registration, and so do those of apps gone at launch. */
    @Test
    fun testARemovedAppsMissesGo() = runTest {
        val preferences = MemoryStore()
        val misses = CopyMisses(preferences)
        val app = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val kept = WebApp("Guide", URI("https://guide.example.ts.net/"), discovered = true)
        for (host in listOf(app.host, kept.host, "gone.example.ts.net")) misses.note(CopyMisses.Kind.None, host)
        registration(preferences).forget(app, apps = listOf(kept))
        assertNull(misses.counts(app.host))
        assertNotNull(misses.counts("gone.example.ts.net"))
        registration(preferences).sweep(keeping = listOf(kept), memberships = emptyList())
        assertNull("a host with no key left", misses.counts("gone.example.ts.net"))
        assertEquals(CopyMisses.Counts(none = 1), misses.counts(kept.host))
    }

    /**
     * Android only: on Android 13 and later, a phone Ovenlight hasn't asked yet tells a computer
     * without Pilot Light that it takes the app's notifications, so a notification it turns away
     * counts. Once asked, or once the computer has Pilot Light, it says what Android shows, as
     * it does on Android 12 and earlier.
     */
    @Test
    fun testAPhoneNotAskedYetTakesNotificationsUntilPilotLight() {
        val preferences = MemoryStore()
        val push = registration(preferences, sdk = 33)
        val app = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val key = keys.key(app.host, owner = true, create = true)!!
        fun alerts(push: PushRegistration) = json(push.due(app)!!.first)["alerts"]
        notices.enabled = false
        assertFalse("Android shows them only once asked", push.alerts(app))
        assertEquals("not asked yet, and no Pilot Light", JsonPrimitive(true), alerts(push))
        assertEquals("Android 12 and earlier: off means the person's no", JsonPrimitive(false), alerts(registration(preferences, sdk = 32)))
        push.setOn(false, app)
        assertEquals("turned off in its menu", JsonPrimitive(false), alerts(push))
        push.setOn(true, app)
        push.replied(app.host, push = false, notifies = true)
        assertEquals("Pilot Light: asked at once, so off until allowed", JsonPrimitive(false), alerts(push))
        push.replied(app.host, push = false, notifies = false)
        push.asked()
        assertEquals("asked, and not allowed", JsonPrimitive(false), alerts(push))
        notices.enabled = true
        assertEquals(PushRegistration.body(keys.publicKey(key), null, alerts = true, sleep = true), push.due(app)?.first)
    }

    /** A phone on Android 13 or later that Ovenlight hasn't asked for notifications yet. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.unaskedPhone(address: FakeAddress, relay: FakeRelay): PushRegistration {
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        val push = PushRegistration(
            keys, MemoryStore(), nodes, backgroundScope, notices, address, { emptyList() }, io = StandardTestDispatcher(testScheduler),
            relaySession = relay.session, sdk = 33,
        )
        relay.challenge = { backgroundScope.launch { push.answerClaim(it) } }
        notices.enabled = false
        return push
    }

    /**
     * Ovenlight comes to the front and registers [app] with [connector], and again as the replies,
     * Firebase and the relay bring: how many registrations went.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.registrations(push: PushRegistration, app: WebApp, connector: FakeConnector): Int {
        val before = connector.bodies.size
        push.cameToFront()
        repeat(3) {
            push.registerIfDue(app, connector.session)
            runCurrent()
        }
        return connector.bodies.size - before
    }

    private val houseGuide = WebApp("House Guide", URI("https://guide.other.ts.net/"), membershipID = "m1", sharedBy = "Riley")

    /**
     * Android only: the registration that carries the address says off until the person allows
     * notifications, so the one that said on while Ovenlight hadn't asked never reaches a phone.
     * Its computer keeps copies for guests, so the address is wanted for the wakes alone, and
     * Firebase starts once and stays.
     */
    @Test
    fun testTheRegistrationWithTheAddressSaysOffUntilAllowed() = runTest {
        val address = FakeAddress()
        val relay = FakeRelay()
        val push = unaskedPhone(address, relay)
        val connector = FakeConnector(copies = true)
        registrations(push, houseGuide, connector)
        val addressed = connector.bodies.filter { "to" in it }
        assertTrue("a registration carried the address", addressed.isNotEmpty())
        assertEquals("off until allowed", listOf(JsonPrimitive(false)), addressed.map { it["alerts"] }.distinct())
        assertEquals("Firebase started once, and stays", 1 to 0, address.started to address.deleted)
        assertEquals(FakeAddress.fid(1), push.fcmAddress)
        assertEquals("one claim", 1, relay.requests().count { it == "POST /v1/phone/claim" })
    }

    /**
     * Android only: a phone Ovenlight hasn't asked yet doesn't start Firebase for a computer with
     * Pilot Light and nothing else for it, though its first registration there says on, before
     * the phone knows the computer has it: the registration after that says off, and its reply is
     * the one followed.
     */
    @Test
    fun testAPhoneNotAskedYetStartsNothingForAComputerWithPilotLight() = runTest {
        val address = FakeAddress()
        val relay = FakeRelay()
        val push = unaskedPhone(address, relay)
        val connector = FakeConnector()
        registrations(push, houseGuide, connector)
        assertEquals("Firebase never started", 0, address.started)
        assertEquals("nothing reached the relay", emptyList<String>(), relay.requests())
        assertEquals("on, then off once a reply said Pilot Light", listOf(JsonPrimitive(true), JsonPrimitive(false)), connector.bodies.map { it["alerts"] })
        assertTrue("no address went", connector.bodies.none { "to" in it })
        assertTrue(push.hasPilotLight(houseGuide.host))
    }

    /** Android only: the same for a computer that gets Pilot Light later, as when its owner buys it. */
    @Test
    fun testAPhoneNotAskedYetStartsNothingWhenItsComputerGetsPilotLight() = runTest {
        val address = FakeAddress()
        val relay = FakeRelay()
        val push = unaskedPhone(address, relay)
        val connector = FakeConnector(notifies = false)
        registrations(push, houseGuide, connector)
        assertFalse(push.hasPilotLight(houseGuide.host))
        connector.notifies = true
        registrations(push, houseGuide, connector)
        assertEquals("Firebase never started", 0, address.started)
        assertEquals("nothing reached the relay", emptyList<String>(), relay.requests())
        assertEquals(listOf(JsonPrimitive(true), JsonPrimitive(true), JsonPrimitive(false)), connector.bodies.map { it["alerts"] })
        assertTrue("no address went", connector.bodies.none { "to" in it })
    }

    /**
     * Android only: a computer whose Pilot Light comes, goes and comes again costs a phone
     * Ovenlight hasn't asked one registration more each time it comes, and no more.
     */
    @Test
    fun testAPhoneNotAskedYetRegistersOnceMoreEachTimePilotLightComes() = runTest {
        val address = FakeAddress()
        val relay = FakeRelay()
        val push = unaskedPhone(address, relay)
        val connector = FakeConnector()
        val sent = listOf(true, false, true).map { notifies ->
            connector.notifies = notifies
            registrations(push, houseGuide, connector)
        }
        assertEquals("the registration, and one more when Pilot Light comes", listOf(2, 1, 2), sent)
        assertEquals("Firebase never started", 0, address.started)
        assertEquals("nothing reached the relay", emptyList<String>(), relay.requests())
    }

    /**
     * Android only: a registration that carries the address says off for a phone Ovenlight
     * hasn't asked, even once its computer answered as one without Pilot Light, which takes the
     * host out of the computers with it but leaves the address wanted.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAnAddressedRegistrationSaysOffForAPhoneNotAskedYet() = runTest {
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        val relay = FakeRelay()
        val push = PushRegistration(
            keys, MemoryStore(), nodes, backgroundScope, notices, FakeAddress(), { emptyList() }, io = StandardTestDispatcher(testScheduler),
            relaySession = relay.session, sdk = 33,
        )
        relay.challenge = { backgroundScope.launch { push.answerClaim(it) } }
        val app = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val posted = Channel<JsonObject>(Channel.UNLIMITED)
        val answers = Channel<FetchResponse>(Channel.UNLIMITED)
        val send: Send = { request ->
            posted.send(json(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()))
            answers.receive()
        }
        val session = { send }
        val pushes = FetchResponse(200, """{"push":true,"notifies":true}""".toByteArray())
        val notFound = FetchResponse(404, """{"error":"404 page not found","code":"not_found"}""".toByteArray(), mapOf("Ovenlight-Error" to "not_found"))
        notices.enabled = false
        // Its computer says it has Pilot Light, and the relay comes to hold the app's grant.
        push.registerIfDue(app, session)
        posted.receive()
        answers.send(pushes)
        runCurrent()
        var addressed = false
        repeat(3) {
            if (addressed) return@repeat
            push.registerIfDue(app, session)
            runCurrent()
            val sent = posted.tryReceive().getOrNull() ?: return@repeat
            addressed = sent["to"] != null
            answers.send(if (addressed) notFound else pushes)
            runCurrent()
        }
        assertTrue("a registration carried the address", addressed)
        assertFalse(push.hasPilotLight(app.host))
        val body = json(push.due(app)!!.first)
        assertNotNull("the address still goes", body["to"])
        assertEquals("not asked, and the computer could deliver to it", JsonPrimitive(false), body["alerts"])
    }

    /**
     * Android only: an app's notifications show while its menu, Android and the app's channel
     * all allow them, and the sleep alert while Android and its own channel do. The registration
     * tells its connector so.
     */
    @Test
    fun testAlertsFollowTheMenuAndAndroid() {
        val push = registration()
        val app = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        assertTrue(push.alerts(app))
        assertTrue(push.sleep())
        push.setOn(false, app)
        assertFalse("turned off in its menu", push.alerts(app))
        assertTrue(push.sleep())
        val key = keys.key(app.host, owner = true, create = true)!!
        assertEquals(PushRegistration.body(keys.publicKey(key), null, alerts = false, sleep = true), push.due(app)?.first)
        // Only an owner's phone has the sleep alert: another owner's connector isn't told this phone has it.
        val shared = WebApp("House Guide", URI("https://guide.other.ts.net/"), membershipID = "m1", sharedBy = "Riley")
        val guestKey = keys.key(shared.host, owner = false, create = true)!!
        assertEquals(PushRegistration.body(keys.publicKey(guestKey), null, alerts = true, sleep = false), push.due(shared)?.first)
        push.setOn(true, app)
        assertTrue(push.alerts(app))
        notices.blocked += PushChannels.app("Chores.Example.ts.net.")
        assertFalse("its channel blocked", push.alerts(app))
        assertTrue(push.sleep())
        notices.blocked.clear()
        notices.blocked += PushChannels.COMPUTERS
        assertTrue(push.alerts(app))
        assertFalse("the sleep alert's channel blocked", push.sleep())
        notices.blocked.clear()
        notices.enabled = false
        assertFalse("notifications not allowed", push.alerts(app))
        assertFalse(push.sleep())
        assertEquals(PushRegistration.body(keys.publicKey(key), null, alerts = false, sleep = false), push.due(app)?.first)
    }

    /**
     * Android only: Firebase sleeps until a connector's reply says it has something to send, starts
     * at the first that does, and its registration and installation go once none does. Without the
     * project's settings it never starts.
     */
    @Test
    fun testFirebaseStartsOnlyOnceAConnectorHasSomethingToSend() = runTest {
        val preferences = MemoryStore()
        val address = FakeAddress()
        val push = registration(preferences, address)
        var addresses = 0
        push.onAddress = { addresses++ }
        val chores = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val guide = WebApp("Guide", URI("https://guide.example.ts.net/"), discovered = true)
        push.replied(chores.host, push = false)
        assertEquals("no reply says push", 0, address.started)
        assertNull(push.fcmAddress)
        push.replied(chores.host, push = true)
        assertEquals(1, address.started)
        assertEquals(FakeAddress.fid(1), push.fcmAddress)
        assertEquals("Pilot Light's test that waited for an address hears of it", 1, addresses)
        val key = keys.key(chores.host, owner = true, create = true)!!
        assertEquals(
            "a registration carries it once the relay holds the app's grant (testDueWithholdsTheAddressAndGrantUntilTheRelayConfirms)",
            PushRegistration.body(keys.publicKey(key), null, alerts = true, sleep = true), push.due(chores)?.first,
        )
        push.replied(guide.host, push = true)
        assertEquals("started once", 1, address.started)
        push.replied(chores.host, push = false)
        assertEquals("one connector still has something to send", 0, address.deleted)
        assertEquals(FakeAddress.fid(1), registration(preferences, address).fcmAddress)
        push.forget(guide, apps = listOf(chores))
        assertEquals("the last one went", 1, address.deleted)
        assertNull(push.fcmAddress)
        assertEquals(PushRegistration.body(keys.publicKey(key), null, alerts = true, sleep = true), push.due(chores)?.first)

        push.replied(chores.host, push = true)
        push.addressChanged(FakeAddress.fid(9))
        assertEquals("a new address replaces it", FakeAddress.fid(9), push.fcmAddress)
        assertEquals(3, addresses)
        push.sweep(keeping = listOf(guide), memberships = emptyList())
        assertEquals("an app gone at launch takes its reply with it", 2, address.deleted)
        assertNull(push.fcmAddress)

        val unavailable = FakeAddress(available = false)
        val without = registration(MemoryStore(), unavailable)
        without.replied(chores.host, push = true)
        assertEquals("no project settings, no Firebase", 0, unavailable.started)
        assertNull(without.fcmAddress)
    }

    /** Google Play services gone for a moment, while it updates say, keeps the address: only no connector wanting one deletes it. */
    @Test
    fun testPlayServicesAMomentAwayKeepsTheAddress() = runTest {
        val address = FakeAddress()
        val push = registration(MemoryStore(), address)
        push.replied("chores.example.ts.net", push = true)
        assertEquals(FakeAddress.fid(1), push.fcmAddress)
        address.available = false
        push.replied("chores.example.ts.net", push = true)
        push.retryDelete()
        assertEquals(0, address.deleted)
        assertEquals(FakeAddress.fid(1), push.fcmAddress)
        address.available = true
        push.replied("chores.example.ts.net", push = true)
        assertEquals("nothing started again", 1, address.started)
    }

    /**
     * Android only: an address Firebase hands over after its start stopped waiting is taken while
     * a connector still wants one, and a start that gave none is tried again at the first look
     * after each return to the front, not at every look, until one comes. No address is taken
     * while none is wanted.
     */
    @Test
    fun testALateAddressIsTakenAndAStartTriedAgain() = runTest {
        val host = "chores.example.ts.net"
        val late = FakeAddress().apply { gives = false }
        val push = registration(MemoryStore(), late)
        var addresses = 0
        push.onAddress = { addresses++ }
        push.replied(host, push = true)
        assertNull(push.fcmAddress)
        push.addressChanged(FakeAddress.fid(1))
        assertEquals("taken late", FakeAddress.fid(1), push.fcmAddress)
        assertEquals(1, addresses)

        val failing = FakeAddress().apply { gives = false }
        val again = registration(MemoryStore(), failing)
        again.replied(host, push = true)
        again.registerAll()
        again.replied(host, push = true)
        assertEquals("not at each look or reply", 1, failing.started)
        again.cameToFront()
        again.registerAll()
        again.registerAll()
        assertEquals("once after a return to the front", 2, failing.started)
        failing.gives = true
        again.cameToFront()
        again.registerAll()
        assertEquals(FakeAddress.fid(3), again.fcmAddress)
        again.cameToFront()
        again.registerAll()
        again.registerAll()
        assertEquals("and not once it has one", 3, failing.started)
        assertEquals("which is refreshed instead, once after a return (testEachReturnToTheFrontRefreshesFirebasesRegistration)", 1, failing.refreshed)

        val unwanted = registration(MemoryStore())
        unwanted.addressChanged(FakeAddress.fid(5))
        assertNull("none wanted", unwanted.fcmAddress)
    }

    /**
     * Android only: a start of Firebase that gave no address is owed a deletion all the same,
     * since Firebase keeps what it started (rule 6): it goes once no connector wants an address,
     * in a later process too, and never while one still does.
     */
    @Test
    fun testAStartThatGaveNoAddressIsDeletedOnceNoneIsWanted() = runTest {
        val preferences = MemoryStore()
        val address = FakeAddress().apply { gives = false }
        val push = registration(preferences, address)
        val chores = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        push.replied(chores.host, push = true)
        push.retryDelete()
        registration(preferences, address).retryDelete()
        assertEquals("not while a connector wants an address", 0, address.deleted)
        // Its only app with something to send is muted.
        push.replied(chores.host, push = false)
        assertEquals(1, address.deleted)

        push.replied(chores.host, push = true)
        assertEquals(2, address.started)
        registration(preferences, address).forget(chores, apps = emptyList())
        assertEquals("removed after a relaunch", 2, address.deleted)
        registration(preferences, address).retryDelete()
        assertEquals("done once Google confirms it", 2, address.deleted)
        assertNull(push.fcmAddress)
    }

    /**
     * Android only: a deletion Google doesn't confirm is owed, and tried again at each launch and
     * when the network comes back, starting nothing else, until it goes through (rule 6). An
     * address wanted again meanwhile settles it.
     */
    @Test
    fun testADeletionGoogleDoesntConfirmIsTriedAgain() = runTest {
        val preferences = MemoryStore()
        val address = FakeAddress().apply { deletes = false }
        val push = registration(preferences, address)
        val host = "chores.example.ts.net"
        push.replied(host, push = true)
        push.replied(host, push = false)
        assertEquals(1, address.deleted)
        assertNull("no registration carries the address meanwhile", push.fcmAddress)
        val relaunched = registration(preferences, address)
        relaunched.retryDelete()
        assertEquals("tried again at launch", 2, address.deleted)
        address.deletes = true
        relaunched.retryDelete()
        assertEquals("and when the network comes back", 3, address.deleted)
        relaunched.retryDelete()
        registration(preferences, address).retryDelete()
        assertEquals("done once Google confirms it", 3, address.deleted)
        assertEquals("starting nothing", 1, address.started)

        address.deletes = false
        relaunched.replied(host, push = true)
        relaunched.replied(host, push = false)
        assertEquals(4, address.deleted)
        relaunched.replied(host, push = true)
        assertEquals(FakeAddress.fid(3), relaunched.fcmAddress)
        registration(preferences, address).retryDelete()
        assertEquals("a registration made since is kept", 4, address.deleted)
    }

    /**
     * Android only: on Android 13 and later Ovenlight asks for notifications once a reply says the
     * app can send them, whether or not its computer has anything to send yet, as the reply
     * arrives, and once. Not where Firebase can't run, without Play services or its settings.
     */
    @Test
    fun testAsksForNotificationsOnceAReplySaysTheAppSendsThem() {
        val preferences = MemoryStore()
        val push = registration(preferences)
        var heard = 0
        push.onNotifies = { heard++ }
        val guide = WebApp("House Guide", URI("https://guide.other.ts.net/"), membershipID = "m1", sharedBy = "Riley")
        notices.enabled = false
        assertNull("no reply yet", push.askFor(listOf(guide), sdk = 33))
        push.replied(guide.host, push = false, notifies = true)
        assertEquals("asked as the reply arrives", 1, heard)
        assertEquals("a guest's app with nothing to send yet", guide, push.askFor(listOf(guide), sdk = 33))
        assertNull("Android 12 and earlier show notifications unasked", push.askFor(listOf(guide), sdk = 32))
        notices.enabled = true
        assertNull("allowed already", push.askFor(listOf(guide), sdk = 33))
        notices.enabled = false
        assertNull("Firebase can't run", registration(preferences, FakeAddress(available = false)).askFor(listOf(guide), sdk = 33))
        push.replied(guide.host, push = false, notifies = false)
        assertEquals(1, heard)
        assertNull("its computer lost Pilot Light", push.askFor(listOf(guide), sdk = 33))
        push.replied(guide.host, push = false, notifies = true)
        push.asked()
        assertNull("once", push.askFor(listOf(guide), sdk = 33))
    }

    /**
     * An owner covered any way (a purchase here, a restore, a new phone, a purchase on the other
     * store) is asked for notifications once: the first reply from their computer that says its
     * app sends them asks, and once asked, no reply or later launch asks again.
     */
    @Test
    fun testAnOwnerCoveredAnyWayIsAskedOnce() {
        val preferences = MemoryStore()
        val push = registration(preferences)
        val chores = WebApp("Chores", URI("https://chores.tail1.ts.net/"), discovered = true)
        val notes = WebApp("Notes", URI("https://notes.tail1.ts.net/"), discovered = true)
        notices.enabled = false
        push.replied(chores.host, push = true, notifies = true)
        assertEquals(chores, push.askFor(listOf(chores, notes), sdk = 33))
        push.asked()
        assertTrue(preferences.getBoolean(PushRegistration.ASKED_KEY))
        push.replied(notes.host, push = true, notifies = true)
        assertNull("another computer's reply", push.askFor(listOf(chores, notes), sdk = 33))
        assertNull("the next launch", registration(preferences).askFor(listOf(chores, notes), sdk = 33))
    }

    /**
     * Ovenlight's line waits for the screen to clear, and shows then only if it should still
     * ask: not after Android's own question came first (a purchase's, say), nor once
     * notifications are allowed.
     */
    @Test
    fun testANotificationLineWaitingWhileAndroidAsksIsDropped() {
        val push = registration(MemoryStore())
        val guide = WebApp("House Guide", URI("https://guide.other.ts.net/"), membershipID = "m1", sharedBy = "Riley")
        notices.enabled = false
        push.replied(guide.host, push = false, notifies = true)
        val waiting = mutableListOf<() -> Unit>()
        val shown = mutableListOf<WebApp>()
        fun ask() = push.askWhenClear({ listOf(guide) }, sdk = 33, whenClear = { waiting += it }) { shown += it }

        ask()
        notices.enabled = true
        waiting.removeAt(0)()
        assertEquals("allowed meanwhile", emptyList<WebApp>(), shown)
        notices.enabled = false
        ask()
        waiting.removeAt(0)()
        assertEquals(listOf(guide), shown)
        ask()
        push.asked()
        waiting.removeAt(0)()
        assertEquals("Android asked meanwhile", listOf(guide), shown)
        ask()
        assertTrue("nothing waits once asked", waiting.isEmpty())
    }

    /**
     * Android only: a registration on its way when what it says changes (the address arrives, or
     * the app's switch flips) is sent again as it is now once it's answered, not left standing.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARegistrationOnItsWayIsSentAgainWhenWhatItSaysChanges() = runTest {
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        val relay = FakeRelay()
        val push = PushRegistration(
            keys, MemoryStore(), nodes, backgroundScope, notices, FakeAddress(), { emptyList() }, io = StandardTestDispatcher(testScheduler), relaySession = relay.session,
        )
        relay.challenge = { backgroundScope.launch { push.answerClaim(it) } }
        val app = WebApp("Recipes", URI("https://recipes.example.ts.net/"), discovered = true)
        val posted = Channel<JsonObject>(Channel.UNLIMITED)
        val answers = Channel<FetchResponse>(Channel.UNLIMITED)
        val send: Send = { request ->
            posted.send(json(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()))
            answers.receive()
        }
        val session = { send }
        val pushes = """{"push":true,"notifies":true}""".toByteArray()

        push.registerIfDue(app, session)
        assertNull(posted.receive()["to"])
        // Another app's reply starts Firebase while this one is on its way.
        push.replied("pantry.example.ts.net", push = true)
        runCurrent()
        assertEquals(FakeAddress.fid(1), push.fcmAddress)
        answers.send(FetchResponse(200, pushes))
        assertNull("sent again as it is now, before the relay holds its grant", posted.receive()["to"])
        answers.send(FetchResponse(200, pushes))
        runCurrent()
        // The relay holds it now: registerAll sends it again with the address, as this does here, where the app has no node.
        push.registerIfDue(app, session)
        assertEquals(JsonPrimitive(FakeAddress.fid(1)), posted.receive()["to"]?.jsonObject?.get("fcm")?.jsonObject?.get("fid"))
        answers.send(FetchResponse(200, pushes))
        runCurrent()
        push.registerIfDue(app, session)
        runCurrent()
        assertTrue("sent once it stands", posted.isEmpty)

        push.setOn(false, app)
        push.registerIfDue(app, session)
        assertEquals(JsonPrimitive(false), posted.receive()["alerts"])
        push.setOn(true, app)
        answers.send(FetchResponse(200, pushes))
        assertEquals("the switch as it is now", JsonPrimitive(true), posted.receive()["alerts"])
        answers.send(FetchResponse(200, pushes))
        runCurrent()
        assertTrue(posted.isEmpty)
    }

    /**
     * The push address, one per install, goes only to a computer whose last answer said it has
     * Pilot Light and something to send this phone (`push`): two owners comparing registrations
     * would otherwise find the same one. An answer that turns that on registers again with it at
     * once, so the first notification isn't lost, and one that turns it off at once without it.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testOnlyAComputerWithPilotLightGetsThePushAddress() = runTest {
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        val relay = FakeRelay()
        val push = PushRegistration(
            keys, MemoryStore(), nodes, backgroundScope, notices, FakeAddress(), { emptyList() }, io = StandardTestDispatcher(testScheduler), relaySession = relay.session,
        )
        relay.challenge = { backgroundScope.launch { push.answerClaim(it) } }
        val app = WebApp("Recipes", URI("https://recipes.example.ts.net/"), discovered = true)
        val posted = Channel<JsonObject>(Channel.UNLIMITED)
        val answers = Channel<FetchResponse>(Channel.UNLIMITED)
        val send: Send = { request ->
            posted.send(json(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()))
            answers.receive()
        }
        val session = { send }
        fun answer(push: Boolean, notifies: Boolean) = FetchResponse(200, """{"push":$push,"notifies":$notifies}""".toByteArray())
        fun JsonObject.address() = this["to"]?.jsonObject?.get("fcm")?.jsonObject?.get("fid")
        // Another computer's answer started Firebase.
        push.replied("pantry.example.ts.net", push = true, notifies = true)
        runCurrent()
        assertEquals(FakeAddress.fid(1), push.fcmAddress)

        push.registerIfDue(app, session)
        assertNull("no answer yet", posted.receive()["to"])
        answers.send(answer(push = false, notifies = false))
        runCurrent()
        push.cameToFront()
        push.registerIfDue(app, session)
        assertNull("no Pilot Light", posted.receive()["to"])
        answers.send(answer(push = false, notifies = true))
        runCurrent()
        push.cameToFront()
        push.registerIfDue(app, session)
        assertNull("Android: Pilot Light, and nothing to send", posted.receive()["to"])
        answers.send(answer(push = true, notifies = true))
        assertEquals("at once", JsonPrimitive(FakeAddress.fid(1)), posted.receive().address())
        answers.send(answer(push = true, notifies = true))
        runCurrent()
        assertTrue("sent once it stands", posted.isEmpty)

        push.cameToFront()
        push.registerIfDue(app, session)
        assertEquals(JsonPrimitive(FakeAddress.fid(1)), posted.receive().address())
        answers.send(answer(push = false, notifies = false))
        assertNull("its Pilot Light ended: at once without it", posted.receive()["to"])
        answers.send(answer(push = false, notifies = false))
        runCurrent()
        assertTrue(posted.isEmpty)
        assertEquals("Firebase stays for the other", FakeAddress.fid(1), push.fcmAddress)
    }

    /**
     * A computer that answers the registration with the address `push: false` and the one without
     * it `push: true` has its first change taken and the next one only after Ovenlight comes to
     * the front again: one PUT, and Firebase deleted once and not started again, not at each turn.
     * The test asks for the registration again after each answer, as registerAll does after each
     * answer and each PUT. A real change still registers once more and puts the grants once.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAComputerFlippingItsAnswerRegistersAtMostOnceMore() = runTest {
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        val relay = FakeRelay()
        val address = FakeAddress()
        val push = PushRegistration(
            keys, MemoryStore(), nodes, backgroundScope, notices, address, { emptyList() }, io = StandardTestDispatcher(testScheduler), relaySession = relay.session,
        )
        relay.challenge = { backgroundScope.launch { push.answerClaim(it) } }
        val chores = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val pantry = "pantry.example.ts.net"
        // Another computer's grant keeps the address bound while Chores' goes, and only Chores has something to send.
        for (host in listOf(chores.host, pantry)) keys.key(host, owner = true, create = true)!!
        push.replied(pantry, push = false, notifies = true)
        push.replied(chores.host, push = true)
        runCurrent()
        push.cameToFront()
        runCurrent()
        assertEquals(FakeAddress.fid(1), push.fcmAddress)
        assertEquals(2, relay.puts.last()["grants"]?.jsonArray?.size)

        /** Registers as often as one is due, up to ten times, the computer answering `push` by whether the registration has the address: the registrations and PUTs that went. */
        fun register(answer: (addressed: Boolean) -> Boolean): Pair<Int, Int> {
            val before = relay.puts.size
            var posts = 0
            val send: Send = { request ->
                posts++
                val addressed = json(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())["to"] != null
                FetchResponse(200, """{"push":${answer(addressed)}}""".toByteArray())
            }
            repeat(10) {
                push.registerIfDue(chores) { send }
                runCurrent()
            }
            return posts to relay.puts.size - before
        }
        val (started, deleted) = address.started to address.deleted
        val (posts, puts) = register { !it }
        // The change, the one it makes due, and the one each app sends as Firebase's registration goes.
        assertEquals("registrations", 3, posts)
        assertEquals("PUTs", 1, puts)
        assertEquals("Firebase deleted", deleted + 1, address.deleted)
        assertEquals("and not started again", started, address.started)

        push.cameToFront()
        runCurrent()
        val (honestPosts, honestPuts) = register { true }
        assertEquals("the change, then the address", 2, honestPosts)
        assertEquals("the grant", 1, honestPuts)
        assertEquals("Firebase started", started + 1, address.started)
    }

    /**
     * A switch turned off and on again while its registration is on its way registers again as it is now once that one is done,
     * its answer lost included, since the computer may hold the one muted. Here, too, the computer's answer to the one after is
     * taken, though the answer before changed `push` the other way.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testASwitchTurnedBackOnItsWayIsTaken() = runTest {
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        val relay = FakeRelay()
        val address = FakeAddress()
        val push = PushRegistration(
            keys, MemoryStore(), nodes, backgroundScope, notices, address, { emptyList() }, io = StandardTestDispatcher(testScheduler), relaySession = relay.session,
        )
        relay.challenge = { backgroundScope.launch { push.answerClaim(it) } }
        val chores = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val pantry = "pantry.example.ts.net"
        for (host in listOf(chores.host, pantry)) keys.key(host, owner = true, create = true)!!
        push.replied(pantry, push = false, notifies = true)
        push.replied(chores.host, push = true)
        runCurrent()
        push.cameToFront()
        runCurrent()
        val posted = Channel<JsonObject>(Channel.UNLIMITED)
        // Whether each answer comes.
        val answers = Channel<Boolean>(Channel.UNLIMITED)
        // An honest computer: something to send this phone while its notifications are on.
        val send: Send = { request ->
            val body = json(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            posted.send(body)
            if (answers.receive()) FetchResponse(200, """{"push":${body["alerts"]}}""".toByteArray()) else null
        }
        val started = address.started

        push.setOn(false, chores)
        push.registerIfDue(chores) { send }
        assertNotNull("muted, with the address", posted.receive()["to"])
        push.setOn(true, chores)
        answers.send(true)
        assertEquals("the switch as it is now", JsonPrimitive(true), posted.receive()["alerts"])
        answers.send(true)
        // And whatever Firebase's start and the relay's grant send after it.
        repeat(10) {
            runCurrent()
            push.registerIfDue(chores) { send }
            runCurrent()
            if (posted.tryReceive().isSuccess) answers.send(true)
        }
        assertEquals("Firebase started again", started + 1, address.started)
        assertEquals("the grant", 2, relay.puts.last()["grants"]?.jsonArray?.size)

        // The same with the muted one's answer lost.
        push.setOn(false, chores)
        push.registerIfDue(chores) { send }
        assertEquals("muted", JsonPrimitive(false), posted.receive()["alerts"])
        push.setOn(true, chores)
        answers.send(false)
        assertEquals("the switch as it is now, with no answer to the one before", JsonPrimitive(true), posted.receive()["alerts"])
        answers.send(true)
    }

    /**
     * An app's menu has its Notifications switch only while its computer's last reply said it
     * has Pilot Light, as each reply changes it, and the app's choice is kept while it's hidden.
     * An app with no connector never has one.
     */
    @Test
    fun testTheNotificationsSwitchShowsOnlyWithPilotLight() {
        val push = registration()
        val chores = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val bookmark = WebApp("Docs", URI("https://docs.example.com/"))
        assertFalse("no reply yet", push.showsSwitch(chores))
        push.replied(chores.host, push = true, notifies = true)
        assertTrue(push.showsSwitch(chores))
        assertEquals("an open menu hears of it", setOf(chores.host), push.pilotLightHosts.value)
        push.setOn(false, chores)
        push.replied(chores.host, push = false, notifies = false)
        assertFalse(push.showsSwitch(chores))
        assertEquals(emptySet<String>(), push.pilotLightHosts.value)
        push.replied(chores.host, push = false, notifies = true)
        assertTrue(push.showsSwitch(chores))
        assertFalse("its choice as it was", push.isOn(chores))
        assertFalse(push.showsSwitch(bookmark))
    }

    /**
     * Each return to the front registers every app again at its computer's next answer, so what
     * changed there since (Pilot Light bought on another phone) reaches this phone's
     * registration in the same process, not at its next launch.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARegistrationGoesAgainAtEachReturnToTheFront() = runTest {
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        val push = PushRegistration(keys, MemoryStore(), nodes, backgroundScope, notices, FakeAddress(), { emptyList() }, io = StandardTestDispatcher(testScheduler))
        val guide = WebApp("House Guide", URI("https://guide.other.ts.net/"), membershipID = "m1", sharedBy = "Riley")
        val posted = Channel<JsonObject>(Channel.UNLIMITED)
        val answers = Channel<FetchResponse>(Channel.UNLIMITED)
        val session = {
            val send: Send = { request ->
                posted.send(json(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()))
                answers.receive()
            }
            send
        }

        push.registerIfDue(guide, session)
        val first = posted.receive()
        answers.send(FetchResponse(200, """{"push":false,"notifies":false}""".toByteArray()))
        runCurrent()
        push.registerIfDue(guide, session)
        runCurrent()
        assertTrue("sent once it stands", posted.isEmpty)
        // Its owner buys Pilot Light on another phone while Ovenlight is away.
        push.cameToFront()
        push.registerIfDue(guide, session)
        assertEquals("the same registration again", first, posted.receive())
        answers.send(FetchResponse(200, """{"push":true,"notifies":true}""".toByteArray()))
        runCurrent()
        assertTrue(push.hasPilotLight(guide.host))
        assertEquals("Firebase starts", FakeAddress.fid(1), push.fcmAddress)
    }

    /**
     * Android only: each app with a connector has a notification channel named after it, and an
     * owner's phone one for the sleep alert and one for Pilot Light's test; each goes with its app.
     */
    @Test
    fun testChannelsComeAndGoWithTheApps() = runTest {
        var apps = emptyList<WebApp>()
        val push = registration(apps = { apps })
        val chores = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val guide = WebApp("House Guide", URI("https://guide.other.ts.net/"), membershipID = "m1", sharedBy = "Riley")
        val bookmark = WebApp("Docs", URI("https://docs.example.com/"))
        apps = listOf(guide, bookmark)
        push.registerAll()
        assertEquals("a guest gets no sleep alert", mapOf(PushChannels.app(guide.host) to "Riley’s House Guide"), notices.made)
        apps = listOf(chores, guide, bookmark)
        push.registerAll()
        assertEquals(
            mapOf(
                PushChannels.app(chores.host) to "Chores", PushChannels.app(guide.host) to "Riley’s House Guide", PushChannels.COMPUTERS to PushCopy.COMPUTERS_CHANNEL,
                PushChannels.PILOT_LIGHT to "Pilot Light",
            ),
            notices.made,
        )
        push.forget(guide, apps = listOf(chores, bookmark))
        assertEquals(setOf(PushChannels.app(chores.host), PushChannels.COMPUTERS, PushChannels.PILOT_LIGHT), notices.made.keys)
        apps = listOf(bookmark)
        push.registerAll()
        assertEquals("the last owner's app takes the sleep alert's and Pilot Light's", emptyMap<String, String>(), notices.made)
    }

    /**
     * Android only: while this phone keeps the free month it bought, Pilot Light's channel stays
     * with no app of the owner's own, so no sweep takes a reminder off the screen.
     */
    @Test
    fun testPilotLightsChannelStaysWhileAFreeMonthIsKept() = runTest {
        val guide = WebApp("House Guide", URI("https://guide.other.ts.net/"), membershipID = "m1", sharedBy = "Riley")
        val chores = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val preferences = MemoryStore().apply { putString(PilotLightStore.FREE_MONTH_KEY, "1800000000000 monthly") }
        var apps = listOf(chores, guide)
        val push = registration(preferences, apps = { apps })
        push.registerAll()
        apps = listOf(guide)
        push.registerAll()
        assertEquals(setOf(PushChannels.app(guide.host), PushChannels.PILOT_LIGHT), notices.made.keys)
    }

    /** Android only: once the free month's record goes, with no app of the owner's own left, the next sweep takes Pilot Light's channel. */
    @Test
    fun testPilotLightsChannelGoesOnceTheFreeMonthIsCleared() = runTest {
        val guide = WebApp("House Guide", URI("https://guide.other.ts.net/"), membershipID = "m1", sharedBy = "Riley")
        val preferences = MemoryStore().apply { putString(PilotLightStore.FREE_MONTH_KEY, "1800000000000 monthly") }
        val push = registration(preferences, apps = { listOf(guide) })
        push.registerAll()
        assertEquals(setOf(PushChannels.app(guide.host), PushChannels.PILOT_LIGHT), notices.made.keys)
        preferences.remove(PilotLightStore.FREE_MONTH_KEY)
        push.registerAll()
        assertEquals(setOf(PushChannels.app(guide.host)), notices.made.keys)
    }

    /**
     * Android only: a settings change that starts a fresh process, before any computer has
     * answered, registers every app again without deleting their channels.
     */
    @Test
    fun testAFreshProcessKeepsTheChannelsWhenSettingsChange() = runTest {
        val chores = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        registration(apps = { listOf(chores) }).registerAll()
        val made = notices.made.toMap()
        // Android's settings change starts a new process, before any computer has answered.
        registration(apps = { listOf(chores) }).registerAgain()
        assertEquals(made, notices.made)
        // Nor one whose app list couldn't be read, as before the first unlock after a restart.
        registration(apps = { emptyList() }, readInFull = { false }).registerAll()
        assertEquals("a list that didn't load", made, notices.made)
    }

    /**
     * Removing an app deletes its channel, which takes the notifications it showed with it, and
     * leaves other apps': at once, or at the launch's sweep for an app a removal cut short.
     */
    @Test
    fun testForgettingAnAppClearsItsDeliveredNotifications() = runTest {
        val chores = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val guide = WebApp("House Guide", URI("https://guide.other.ts.net/"), membershipID = "m1", sharedBy = "Riley")
        val push = registration(apps = { listOf(chores, guide) })
        push.registerAll()
        keys.key(guide.host, owner = false, create = true)
        push.forget(chores, apps = listOf(guide))
        assertEquals(setOf(PushChannels.app(guide.host), PushChannels.COMPUTERS, PushChannels.PILOT_LIGHT), notices.made.keys)
        push.sweep(keeping = emptyList(), memberships = emptyList())
        assertEquals("the sweep's", setOf(PushChannels.COMPUTERS, PushChannels.PILOT_LIGHT), notices.made.keys)
    }

    /**
     * Android only: a message shows on its app's channel, with no network call, and nothing shows
     * for one this phone can't open, or on a channel Android blocks. A wake shows nothing and
     * hands its record to the mailbox.
     */
    @Test
    fun testDeliveryShowsWhatAKeyOpensOnItsAppsChannel() = runTest {
        val host = "chores.example.ts.net"
        val key = keys.key(host, owner = true, create = true)!!
        val woken = mutableListOf<String?>()
        val delivery = PushDelivery({ keys.all() }, sealing, notices, PushSeen(MemoryStore()), { true }) { woken += it?.decodeToString() }
        val now = Instant.ofEpochSecond(1_760_300_060)
        val app = """{"v":1,"kind":"app","host":"$host","app":"Chores","title":"Bins tonight","body":"Green bin out by 8.","path":"/today","id":"a","at":1760300000}"""
        val sealed = sealing.sealPush(app, key)
        delivery.receive(mapOf("s" to sealed), now)
        val shown = PushPresentation("Bins tonight", "Chores", "Green bin out by 8.", host, quiet = false)
        assertEquals(listOf(FakeNotices.Posted(PushChannels.app(host), "$host a", shown, sealed)), notices.posted)
        val down = """{"v":1,"kind":"down","computer":"Riley’s Mac","apps":["Chores"],"id":"d","at":1760300000}"""
        val sealedDown = sealing.sealPush(down, key)
        delivery.receive(mapOf("s" to sealedDown), now)
        assertEquals(
            "the sleep alert, on its own channel, its tap opening Pilot Light from no app node", Triple(PushChannels.COMPUTERS, sealedDown, null),
            notices.posted.last().let { Triple(it.channel, it.tap, it.node) },
        )
        assertEquals(emptyList<String?>(), woken)

        notices.posted.clear()
        for (data in listOf(mapOf("s" to "AAAA"), mapOf("s" to "not base64"), mapOf("s" to sealing.sealPush(app, sealing.newPushKey())), mapOf("title" to "Bins"))) {
            delivery.receive(data, now)
        }
        notices.blocked += PushChannels.app(host)
        delivery.receive(mapOf("s" to sealed), now)
        notices.blocked.clear()
        notices.enabled = false
        delivery.receive(mapOf("s" to sealed), now)
        notices.enabled = true
        delivery.receive(mapOf("w" to "1"), now)
        delivery.receive(mapOf("w" to "1", "r" to Base64.getEncoder().encodeToString("record".toByteArray())), now)
        assertEquals("nothing shows", emptyList<FakeNotices.Posted>(), notices.posted)
        assertEquals("each wake runs the mailbox, with its record", listOf(null, "record"), woken)
    }

    /** Android only: a shared app's channel names its owner, so Android's list tells it from the phone's own app of the same name. */
    @Test
    fun testASharedAppsChannelNamesItsOwner() {
        val own = WebApp("Recipes", URI("https://recipes.tailabc123.ts.net/"), discovered = true)
        val riley = WebApp("Recipes", URI("https://recipes.taildef456.ts.net/"), membershipID = "m1", sharedBy = "Riley")
        val channels = PushChannels.of(listOf(own, riley))
        assertEquals("Recipes", channels[PushChannels.app(own.host)]?.name)
        assertEquals("Riley’s Recipes", channels[PushChannels.app(riley.host)]?.name)
    }

    /** Android only: the apps' channels sit in an Apps group and Ovenlight's own in an Ovenlight group, each with its line. */
    @Test
    fun testEachChannelSitsInItsGroupWithItsLine() {
        val own = WebApp("Recipes", URI("https://recipes.tailabc123.ts.net/"), discovered = true)
        val riley = WebApp("Recipes", URI("https://recipes.taildef456.ts.net/"), membershipID = "m1", sharedBy = "Riley")
        assertEquals(
            mapOf(
                PushChannels.app(own.host) to PushChannel("Recipes", "Notifications from Recipes", PushChannels.APPS_GROUP),
                PushChannels.app(riley.host) to PushChannel("Riley’s Recipes", "Notifications from Riley’s Recipes", PushChannels.APPS_GROUP),
                PushChannels.COMPUTERS to PushChannel("Offline alerts", "When a computer you leave on can’t be reached, and when it’s back", PushChannels.OVENLIGHT_GROUP),
                PushChannels.PILOT_LIGHT to PushChannel("Pilot Light", "The test notification, and reminders before your free month ends", PushChannels.OVENLIGHT_GROUP),
            ),
            PushChannels.of(listOf(own, riley)),
        )
        assertEquals(mapOf("apps" to "Apps", "ovenlight" to "Ovenlight"), PushChannels.groups)
    }

    /** Two apps' messages with the same ID each show: one never replaces the other, or comes quietly as seen before. */
    @Test
    fun testTwoAppsMessagesWithTheSameIDBothShow() = runTest {
        val delivery = PushDelivery({ keys.all() }, sealing, notices, PushSeen(MemoryStore()), { true }) {}
        val now = Instant.ofEpochSecond(1_760_300_060)
        for (host in listOf("chores.example.ts.net", "guide.other.ts.net")) {
            val key = keys.key(host, owner = false, create = true)!!
            delivery.receive(mapOf("s" to sealing.sealPush("""{"v":1,"kind":"app","host":"$host","app":"A","title":"Hi","id":"a","at":1760300000}""", key)), now)
        }
        assertEquals(2, notices.posted.map { it.id }.toSet().size)
        assertFalse("the second came as seen before", notices.posted.last().shown.quiet)
    }

    /** An app turned off in its menu shows nothing that arrives for it, though its connector hasn't heard yet and still sends. */
    @Test
    fun testAnAppTurnedOffInItsMenuNeverAlerts() = runTest {
        val push = registration()
        val app = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val key = keys.key(app.host, owner = true, create = true)!!
        val delivery = PushDelivery({ keys.all() }, sealing, notices, PushSeen(MemoryStore()), push::isOn) {}
        fun message(id: String) = sealing.sealPush("""{"v":1,"kind":"app","host":"chores.example.ts.net","app":"Chores","title":"Bins tonight","id":"$id","at":1760300000}""", key)
        push.setOn(false, app)
        delivery.receive(mapOf("s" to message("a")), Instant.ofEpochSecond(1_760_300_060))
        assertEquals(emptyList<FakeNotices.Posted>(), notices.posted)
        push.setOn(true, app)
        delivery.receive(mapOf("s" to message("b")), Instant.ofEpochSecond(1_760_300_060))
        assertEquals(listOf("Bins tonight"), notices.posted.map { it.shown.title })
    }

    /**
     * Android only: a message sealed with a time no calendar holds (an owner's modified connector)
     * is refused where it's decoded, so nothing shows and the date arithmetic never runs.
     */
    @Test
    fun testAMessageFromBeyondTheCalendarShowsNothing() = runTest {
        val host = "chores.example.ts.net"
        val key = keys.key(host, owner = true, create = true)!!
        val delivery = PushDelivery({ keys.all() }, sealing, notices, PushSeen(MemoryStore()), { true }) {}
        for (at in listOf(Long.MAX_VALUE, 10_000_000_000_000_000, -1L)) {
            val app = """{"v":1,"kind":"app","host":"$host","app":"Chores","title":"Bins tonight","id":"a","at":$at}"""
            delivery.receive(mapOf("s" to sealing.sealPush(app, key)), Instant.ofEpochSecond(1_760_300_060))
            assertNull("at $at", PushMessage.decode(app.toByteArray()))
        }
        val held = """{"v":1,"kind":"down","computer":"Riley","apps":["Chores"],"id":"d","at":1760300000,"until":253402300800}"""
        assertNull("until, too", PushMessage.decode(held.toByteArray()))
        delivery.receive(mapOf("s" to sealing.sealPush(held, key)), Instant.ofEpochSecond(1_760_300_060))
        assertNotNull("the end of year 9999 is in range", PushMessage.decode(held.replace("253402300800", "253402300799").toByteArray()))
        assertEquals(emptyList<FakeNotices.Posted>(), notices.posted)
    }

    /**
     * Only the relay's wakes (`w`) are wakes: an app's message, which Firebase also hands over
     * while Ovenlight is in front, brings no mailbox pass.
     */
    @Test
    fun testOnlyABackgroundPushIsAWake() = runTest {
        val key = keys.key("chores.example.ts.net", owner = true, create = true)!!
        var wakes = 0
        val delivery = PushDelivery({ keys.all() }, sealing, notices, PushSeen(MemoryStore()), { true }) { wakes++ }
        val app = """{"v":1,"kind":"app","host":"chores.example.ts.net","app":"Chores","title":"Chores","body":"Bins","id":"a","at":1760300000}"""
        delivery.receive(mapOf("s" to sealing.sealPush(app, key)), Instant.ofEpochSecond(1_760_300_060))
        delivery.receive(emptyMap())
        assertEquals(0, wakes)
        delivery.receive(mapOf("w" to "1", "r" to "AA=="))
        assertEquals(1, wakes)
    }

    /** Android only: the private keys are on disk only sealed, and the same keys come back after a restart. */
    @Test
    fun testPushKeysAreSealedAndOutlastARestart() {
        val seal = KeySeal.random()
        val file = File(temp.root, "keys.json")
        val key = PushKeys(file, seal, sealing).key("chores.example.ts.net", owner = true, create = true)!!
        val onDisk = file.readText()
        assertFalse("sealed", onDisk.contains(Base64.getEncoder().encodeToString(key)))
        assertArrayEquals("after a restart", key, PushKeys(file, seal, sealing).key("chores.example.ts.net", owner = true, create = false))
        assertNull("under another Keystore key, none", PushKeys(file, KeySeal.random(), sealing).key("chores.example.ts.net", owner = true, create = false))
    }

    /**
     * Android only: a key that fails to open once is not missing: it waits for the next try
     * rather than being replaced, which would leave what was sealed to it unopenable. One the
     * Keystore key never sealed, a Keystore key that's gone or invalid, and one Keystore refuses
     * for good are replaced.
     */
    @Test
    fun testAKeyThatFailsToOpenOnceIsNotReplaced() {
        val seal = FlakySeal()
        val file = File(temp.root, "flaky.json")
        val keys = PushKeys(file, seal, sealing)
        val host = "chores.example.ts.net"
        val key = keys.key(host, owner = true, create = true)!!
        val onDisk = file.readText()
        seal.failure = GeneralSecurityException("Keystore busy")
        assertNull("it waits", keys.key(host, owner = true, create = true))
        assertEquals("and the saved key is kept", onDisk, file.readText())
        seal.failure = null
        assertArrayEquals("the next try opens it", key, keys.key(host, owner = true, create = true))

        // Keystore's refusals come as an InvalidKeyException. Before Android 13, which can't say
        // whether one may pass, one launch's refusal waits and a later launch's replaces it, or a
        // key blob KeyMint refuses for good would leave push silent (from 13: testAKeyKeystoreSaysMayPassWaits).
        seal.failure = InvalidKeyException("Keystore operation failed")
        assertNull("a refusal in one launch waits", keys.key(host, owner = true, create = true))
        val refused = PushKeys(file, seal, sealing, launch = "later").key(host, owner = true, create = true)
        assertNotNull("refused in a later launch too, it's replaced", refused)
        assertFalse(key.contentEquals(refused))
        seal.failure = KeyPermanentlyInvalidatedException()
        val invalidated = keys.key(host, owner = true, create = true)
        assertNotNull("a Keystore key made invalid for good is replaced", invalidated)
        assertFalse(refused.contentEquals(invalidated))

        seal.failure = MissingKeyException()
        val replaced = keys.key(host, owner = true, create = true)
        assertNotNull("a Keystore key that's gone is replaced", replaced)
        assertFalse(invalidated.contentEquals(replaced))
    }

    /** Android only: a keys file that can't be read is never written over, which would lose every key in it. */
    @Test
    fun testAnUnreadableKeysFileIsKept() {
        val file = File(temp.root, "keys.json").apply { writeText("{not json") }
        val keys = PushKeys(file, KeySeal.random(), sealing)
        assertNull(keys.key("chores.example.ts.net", owner = true, create = true))
        keys.delete("chores.example.ts.net")
        assertEquals("{not json", file.readText())
    }

    /**
     * Android only: a Keystore that keeps refusing, or a keys file that can't be written, makes
     * no key, and its registration waits for the next look instead of ending Ovenlight.
     */
    @Test
    fun testAKeyThatCantBeKeptIsNone() {
        val refusing = object : CopySeal {
            override fun seal(plain: ByteArray, name: String): ByteArray = throw GeneralSecurityException("refused")

            override fun open(sealed: ByteArray, name: String): ByteArray = throw GeneralSecurityException("refused")

            override val isLocked = false

            override fun newKey() = throw ProviderException("no key")
        }
        val app = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        val refused = PushKeys(File(temp.root, "refused.json"), refusing, sealing)
        assertNull(refused.key(app.host, owner = true, create = true))
        assertNull("no registration is due", PushRegistration(refused, MemoryStore(), nodes, CoroutineScope(Dispatchers.Unconfined), notices, FakeAddress(), { emptyList() }, io = Dispatchers.Unconfined).due(app))
        // Its folder is a file.
        val unwritable = PushKeys(File(temp.newFile("taken"), "keys.json"), KeySeal.random(), sealing)
        assertNull(unwritable.key(app.host, owner = true, create = true))
    }

    /**
     * Android only: a key whose file can't be written as its app is removed, with storage full
     * say, stays for the next launch's sweep, and the removal goes on instead of ending Ovenlight.
     */
    @Test
    fun testAKeyThatCantBeDeletedWaitsForTheSweep() = runTest {
        val folder = temp.newFolder("full")
        val keys = PushKeys(File(folder, "keys.json"), KeySeal.random(), sealing)
        val chores = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        keys.key(chores.host, owner = true, create = true)!!
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        val push = PushRegistration(keys, MemoryStore(), nodes, CoroutineScope(Dispatchers.Unconfined), notices, FakeAddress(), { emptyList() }, io = Dispatchers.Unconfined)
        folder.setWritable(false)
        try {
            push.forget(chores, apps = emptyList())
            push.sweep(keeping = emptyList(), memberships = emptyList())
        } finally {
            folder.setWritable(true)
        }
        assertEquals("kept", listOf(chores.host), keys.all().map { it.host })
        push.sweep(keeping = emptyList(), memberships = emptyList())
        assertEquals("the next sweep deletes it", emptyList<String>(), keys.all().map { it.host })
    }

    /**
     * A read of a node on [suffix] listing [peers], each a name and its stable node ID: loaded
     * unless [backend] or [inPoll] say not.
     */
    private fun pinStatus(vararg peers: Pair<String, String>, suffix: String = "example.ts.net", online: Boolean = true, backend: String = "Running", inPoll: Boolean = true): TailnetStatus =
        TailnetStatus.decode(pinJSON(*peers, suffix = suffix, online = online, backend = backend, inPoll = inPoll))!!

    /** [pinStatus] as the node gives it. */
    private fun pinJSON(vararg peers: Pair<String, String>, suffix: String = "example.ts.net", online: Boolean = true, backend: String = "Running", inPoll: Boolean = true): String {
        val listed = peers.mapIndexed { i, (name, id) -> "\"p$i\":{\"DNSName\":\"$name.$suffix.\",\"ID\":\"$id\",\"Online\":$online}" }
        return """{"BackendState":"$backend","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"$suffix"},"Self":{"DNSName":"phone.$suffix.","Online":$inPoll},"Peer":{${listed.joinToString(",")}}}"""
    }

    /** A clock for [NodePins]' hold, read through PushRegistration's now, the apps whose copies a renewal or drop wiped, and the pages taps opened. */
    private class PinClock {
        var now: Instant = Instant.ofEpochSecond(1_760_000_000)
        val wiped = mutableListOf<String>()
        val opened = mutableListOf<String?>()
        val wipe: suspend (WebApp, suspend () -> Unit) -> Unit = { app, rekey -> wiped += app.host; rekey() }
        fun pass(seconds: Long) { now = now.plusSeconds(seconds) }
    }

    /** A registration whose clock is [clock]'s. */
    private fun pinning(
        clock: PinClock, preferences: KeyValueStore = MemoryStore(), forgetPage: (String, Boolean) -> Unit = { _, _ -> }, io: CoroutineDispatcher = Dispatchers.IO,
        closePages: (Set<String>) -> Unit = {},
    ) = PushRegistration(
        keys, preferences, NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        ),
        CoroutineScope(Dispatchers.Unconfined), notices, FakeAddress(), { emptyList() }, now = { clock.now }, io = io, forgetPage = forgetPage, closePages = closePages,
    )

    /** Reads [status] every [every] seconds for [seconds], as a ready node polls, and returns what the last one trusted. */
    private suspend fun PushRegistration.reads(status: TailnetStatus, apps: List<WebApp>, clock: PinClock, seconds: Long, every: Long = 10): Set<String> {
        var trusted = followNodes(status, apps, clock.wipe)
        repeat((seconds / every).toInt()) {
            clock.pass(every)
            trusted = followNodes(status, apps, clock.wipe)
        }
        return trusted
    }

    /**
     * An app's host listed under another stable node ID is a node made anew: its key is made anew
     * once its copies are wiped, the relay's set trades its grant, and no tap opens its page until
     * the next read.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testANewNodeIDRenewsTheKey() = runTest {
        val relay = FakeRelay()
        val clock = PinClock()
        val push = granting(relay, now = { clock.now })
        val old = keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        assertEquals(setOf(chores.host), push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe))
        assertEquals("a node made anew", emptySet<String>(), push.followNodes(pinStatus("chores" to "n2"), listOf(chores), clock.wipe))
        runCurrent()
        val renewed = keys.key(chores.host, owner = true, create = false)!!
        assertFalse("the key wasn't made anew", renewed.contentEquals(old))
        assertEquals(listOf(chores.host), clock.wiped)
        assertEquals(relay.grants(renewed), relay.puts.last()["grants"])
        assertTrue("its copies are still asked for", push.hasPilotLight(chores.host))
        assertEquals("the next read keeps it", setOf(chores.host), push.followNodes(pinStatus("chores" to "n2"), listOf(chores), clock.wipe))
    }

    /** The same stable node ID, read after read, keeps the key, the copies and the taps. */
    @Test
    fun testTheSameNodeIDKeepsEverything() = runTest {
        val clock = PinClock()
        val push = pinning(clock).also { keys.key(chores.host, owner = true, create = true) }
        val key = keys.key(chores.host, owner = true, create = false)!!
        assertEquals(setOf(chores.host), push.reads(pinStatus("chores" to "n1"), listOf(chores), clock, seconds = 7_200))
        assertArrayEquals(key, keys.key(chores.host, owner = true, create = false))
        assertEquals(emptyList<String>(), clock.wiped)
    }

    /** A host with a key and no pin is pinned at its first loaded read, with nothing renewed, and the pin is saved. */
    @Test
    fun testAFirstSightPinsWithoutRenewing() = runTest {
        val clock = PinClock()
        val preferences = MemoryStore()
        val key = keys.key(chores.host, owner = true, create = true)!!
        assertEquals(setOf(chores.host), pinning(clock, preferences).followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe))
        assertArrayEquals(key, keys.key(chores.host, owner = true, create = false))
        assertEquals(emptyList<String>(), clock.wiped)
        assertEquals("a new process holds the pin", emptySet<String>(), pinning(clock, preferences).followNodes(pinStatus("chores" to "n2"), listOf(chores), clock.wipe))
        assertEquals(listOf(chores.host), clock.wiped)
    }

    /** An app's node listed offline is still its node: nothing changes, however long. */
    @Test
    fun testAnOfflineAppNodeKeepsEverything() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        val key = keys.key(chores.host, owner = true, create = true)!!
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        assertEquals(setOf(chores.host), push.reads(pinStatus("chores" to "n1", online = false), listOf(chores), clock, seconds = 3 * 3_600))
        assertArrayEquals(key, keys.key(chores.host, owner = true, create = false))
        assertEquals(emptyList<String>(), clock.wiped)
    }

    /**
     * Reads before the netmap loaded list no peers: a node not yet Running, one Running out of its
     * map poll, and one with no tailnet yet. None starts the hold or drops, however long they go.
     */
    @Test
    fun testAReadBeforeTheMapLoadedNeverDrops() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        keys.key(chores.host, owner = true, create = true)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        for (status in listOf(pinStatus(backend = "Starting"), pinStatus(backend = "NoState", inPoll = false), pinStatus(inPoll = false), pinStatus(suffix = ""))) {
            push.reads(status, listOf(chores), clock, seconds = 2 * 3_600)
        }
        assertTrue(keys.has(chores.host))
        assertEquals(emptyList<String>(), clock.wiped)
        assertEquals("never in the hold", setOf(chores.host), push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe))
    }

    /**
     * A tailnet whose one peer was the app's node, deleted: every loaded read lists no peer. The
     * key stays through the hour's hold, with no tap opening its page, and then goes with its
     * copies and its mailbox reads.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAOnePeerTailnetDropsAfterTheHold() = runTest {
        val relay = FakeRelay()
        val clock = PinClock()
        val push = granting(relay, now = { clock.now })
        keys.key(chores.host, owner = true, create = true)
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        assertEquals("in the hold", emptySet<String>(), push.reads(pinStatus(), listOf(chores), clock, seconds = 3_590))
        assertTrue(keys.has(chores.host))
        push.reads(pinStatus(), listOf(chores), clock, seconds = 10)
        runCurrent()
        assertFalse("the key outlasted the hold", keys.has(chores.host))
        assertEquals(listOf(chores.host), clock.wiped)
        assertFalse("its copies are still asked for", push.hasPilotLight(chores.host))
        assertEquals("its grant was the phone's last, so its row goes", "DELETE", relay.calls.last().method)
    }

    /**
     * Two short sessions an hour apart, as a phone opened for a minute or two, the first long after
     * the node was last listed: the hour runs from the first session's first read, and the second's
     * first loaded read drops the key of a node missing from both.
     */
    @Test
    fun testTwoShortSessionsAnHourApartDrop() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        keys.key(chores.host, owner = true, create = true)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        clock.pass(2 * 3_600)
        push.reads(pinStatus(), listOf(chores), clock, seconds = 170)
        assertTrue("in the hold", keys.has(chores.host))
        clock.pass(3_600 - 170)
        push.followNodes(pinStatus(), listOf(chores), clock.wipe)
        assertFalse("the second session's first read", keys.has(chores.host))
        assertEquals(listOf(chores.host), clock.wiped)
    }

    /**
     * Two hosts dropped at one read, the second's key gone during the first's wipe, as a [PushRegistration.forget] of its
     * app would take it: the second's copies are still wiped before its pin goes.
     */
    @Test
    fun testAHostWhoseKeyWentDuringAnotherDropIsStillWiped() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        val notes = WebApp("Notes", URI("https://notes.example.ts.net/"), discovered = true)
        val apps = listOf(chores, notes)
        for (app in apps) keys.key(app.host, owner = true, create = true)
        push.followNodes(pinStatus("chores" to "n1", "notes" to "m1"), apps, clock.wipe)
        push.followNodes(pinStatus(), apps, clock.wipe)
        clock.pass(3_600)
        val pinned = mutableMapOf<String, String?>()
        push.followNodes(pinStatus(), apps) { app, rekey ->
            if (pinned.isEmpty()) keys.delete(apps.first { it != app }.host)
            pinned[app.host] = push.pinnedNode(app.host)
            clock.wipe(app, rekey)
        }
        assertEquals("a host whose key went was never wiped", apps.map { it.host }.toSet(), clock.wiped.toSet())
        assertEquals("each wiped before its pin went", mapOf(chores.host to "n1", notes.host to "m1"), pinned)
        assertEquals(listOf(null, null), apps.map { push.pinnedNode(it.host) })
    }

    /** Past the hold, a read before the map loaded never drops: only the next loaded read does. */
    @Test
    fun testAnUnloadedReadPastTheHoldNeverDrops() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        keys.key(chores.host, owner = true, create = true)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        push.followNodes(pinStatus(), listOf(chores), clock.wipe)
        clock.pass(3_600)
        for (status in listOf(pinStatus(backend = "Starting"), pinStatus(inPoll = false))) {
            push.followNodes(status, listOf(chores), clock.wipe)
            clock.pass(10)
        }
        assertTrue(keys.has(chores.host))
        assertEquals(emptyList<String>(), clock.wiped)
        push.followNodes(pinStatus(), listOf(chores), clock.wipe)
        assertFalse("the next loaded read", keys.has(chores.host))
    }

    /**
     * An app whose key went comes back with a fresh one, with no word to the person, as a false
     * drop heals: its node listed again under the pinned ID. The drop takes the pin, the read that
     * lists the node pins it again, and a tap opens its page from then on. The next registration,
     * due at once, makes a fresh key and takes it to the connector, and the relay's set takes the
     * fresh key's grant. Once the connector answers that its computer has Pilot Light, the app's
     * copies are asked for again, sealed to the fresh key. Nothing is shown, and the app's switch
     * stays as it was.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAFreshKeyComesOnReturn() = runTest {
        val relay = FakeRelay()
        val clock = PinClock()
        val preferences = MemoryStore()
        val push = granting(relay, preferences, now = { clock.now })
        val old = keys.key(chores.host, owner = true, create = true)!!
        val other = keys.key(guide.host, owner = false, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        push.replied(guide.host, push = true, notifies = true)
        runCurrent()
        fun pins() = Json.decodeFromString<Map<String, NodePins.Pin>>(preferences.getString(PushRegistration.PINS_KEY)!!)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        push.followNodes(pinStatus(), listOf(chores), clock.wipe)
        clock.pass(3_600)
        push.followNodes(pinStatus(), listOf(chores), clock.wipe)
        runCurrent()
        assertFalse("the drop", keys.has(chores.host))
        assertFalse(push.hasPilotLight(chores.host))
        assertNull("the drop takes its pin", pins()[chores.host])
        assertEquals("a tap opens its page from the read that lists it", setOf(chores.host), push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe))
        assertEquals(NodePins.Pin("n1"), pins()[chores.host])
        assertEquals("wiped once, by the drop", listOf(chores.host), clock.wiped)
        assertFalse("no key until its registration", keys.has(chores.host))
        assertNotNull("due at once", push.due(chores))
        runCurrent()
        val fresh = keys.key(chores.host, owner = true, create = false)!!
        assertFalse(fresh.contentEquals(old))
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        assertTrue("its copies are asked for again", push.hasPilotLight(chores.host))
        assertEquals(relay.grants(fresh, other), relay.puts.last()["grants"])
        assertEquals("nothing shown", emptyList<FakeNotices.Posted>(), notices.posted)
        assertTrue("its switch as it was", push.isOn(chores))
    }

    /** A forgotten app's hold goes with its key: a fresh key at the host days later, as a guest's re-invite makes, outlasts one miss. */
    @Test
    fun testAForgottenAppLeavesNoHoldBehind() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        keys.key(chores.host, owner = true, create = true)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        push.followNodes(pinStatus(), listOf(chores), clock.wipe)
        push.forget(chores, apps = emptyList()).joinAll()
        clock.pass(3 * 24 * 3_600)
        keys.key(chores.host, owner = true, create = true)
        push.followNodes(pinStatus(), listOf(chores), clock.wipe)
        assertTrue("one miss starts a hold of its own", keys.has(chores.host))
        assertEquals(emptyList<String>(), clock.wiped)
    }

    /** A key swept with its app gone, as a removal cut short leaves, takes its hold with it, as [testAForgottenAppLeavesNoHoldBehind]. */
    @Test
    fun testASweptAppLeavesNoHoldBehind() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        keys.key(chores.host, owner = true, create = true)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        push.followNodes(pinStatus(), listOf(chores), clock.wipe)
        push.sweep(keeping = emptyList(), memberships = emptyList())
        clock.pass(3 * 24 * 3_600)
        keys.key(chores.host, owner = true, create = true)
        push.followNodes(pinStatus(), listOf(chores), clock.wipe)
        assertTrue("one miss starts a hold of its own", keys.has(chores.host))
    }

    /** A clock set back between two misses starts the hold again from its time, so the drop comes an hour after it. */
    @Test
    fun testAClockSetBackHoldsAnHourFromThen() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        keys.key(chores.host, owner = true, create = true)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        push.followNodes(pinStatus(), listOf(chores), clock.wipe)
        clock.pass(-24 * 3_600)
        push.reads(pinStatus(), listOf(chores), clock, seconds = 3_590)
        assertTrue("in the hold", keys.has(chores.host))
        clock.pass(10)
        push.followNodes(pinStatus(), listOf(chores), clock.wipe)
        assertFalse("an hour after the clock was set back", keys.has(chores.host))
    }

    /** A guest's app follows its own network's node, read through its membership: a node made anew renews the guest's key, still a guest's. */
    @Test
    fun testAGuestRenewsThroughItsMembership() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        val old = keys.key(guide.host, owner = false, create = true)!!
        push.followNodes(pinStatus("guide" to "n1", suffix = "other.ts.net"), listOf(guide), clock.wipe)
        push.reads(pinStatus(), listOf(guide), clock, seconds = 2 * 3_600)
        assertTrue(keys.has(guide.host))
        push.followNodes(pinStatus("guide" to "n2", suffix = "other.ts.net"), listOf(guide), clock.wipe)
        val renewed = keys.all().single { it.host == guide.host }
        assertFalse(renewed.key.contentEquals(old))
        assertFalse("still a guest's", renewed.owner)
        assertEquals(listOf(guide.host), clock.wiped)
    }

    /** A tap opens its page at once, with no wait for its node to come up, when its notification's app node is the host's pin. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAnHonestTapOpensItsPageWithNoWait() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        val sealed = sealedTap(chores.host)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        val opened = mutableListOf<Pair<String?, String?>>()
        push.openTap(tapOf(sealed), "n1") { _, path, node -> opened += path to node }
        assertEquals(listOf<Pair<String?, String?>>("/today" to "n1"), opened)
        assertEquals("no wait", 0L, testScheduler.currentTime)
    }

    /** A tap opens its page only for the app node its notification was posted for: one posted for another opens the start page. */
    @Test
    fun testATapOpensItsPageOnlyForItsNotificationsNode() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        val sealed = sealedTap(chores.host)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        val opened = mutableListOf<Pair<String?, String?>>()
        push.openTap(tapOf(sealed), "n0") { _, path, node -> opened += path to node }
        assertEquals(listOf<Pair<String?, String?>>(null to null), opened)
    }

    /** A notification that names no app node, as one posted before the host was pinned, opens its app's start page. */
    @Test
    fun testATapWithNoNodeIDOpensTheStartPage() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        val sealed = sealedTap(chores.host)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        val opened = mutableListOf<Pair<String?, String?>>()
        push.openTap(tapOf(sealed), null) { _, path, node -> opened += path to node }
        assertEquals(listOf<Pair<String?, String?>>(null to null), opened)
    }

    /** A notification carries the app node its host was pinned to as its message opened, and one for a host not pinned carries none. */
    @Test
    fun testANotificationCarriesTheNodeOfItsKey() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        val delivery = PushDelivery({ keys.all() }, sealing, notices, PushSeen(MemoryStore()), { true }, node = push::pinnedNode) {}
        delivery.receive(mapOf("s" to sealedTap(chores.host)), Instant.ofEpochSecond(1_760_300_000))
        delivery.receive(mapOf("s" to sealedTap(guide.host)), Instant.ofEpochSecond(1_760_300_000))
        assertEquals(listOf("n1", null), notices.posted.map { it.node })
    }

    /** A notification delivered under a key that was renewed, or went, opens nothing when tapped: the tap opens it with the keys of the moment. */
    @Test
    fun testDeliveredNotificationsOfAnOldKeyOpenNothing() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        val message = tapMessage(chores.host)
        val sealed = sealing.sealPush(message, keys.key(chores.host, owner = true, create = true)!!)
        assertEquals(PushRendering.TapTarget.App(chores.host, "/today"), PushRendering.target(sealed, keys.all(), sealing))
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        push.followNodes(pinStatus("chores" to "n2"), listOf(chores), clock.wipe)
        assertNull("renewed", PushRendering.target(sealed, keys.all(), sealing))
        val again = sealing.sealPush(message, keys.key(chores.host, owner = true, create = false)!!)
        push.reads(pinStatus(), listOf(chores), clock, seconds = 3_600)
        assertNull("dropped", PushRendering.target(again, keys.all(), sealing))
        assertEquals("taken off the shade each time", listOf(chores.host, chores.host), notices.removed)
    }

    /**
     * A tap on a sleep alert or its all-clear opens Pilot Light's screen, where its switch and
     * quiet hours are, only once one of the owner's own apps' keys opens it: one sealed to a key
     * this phone doesn't hold, or to a guest's, opens nothing. An app's message still opens its app.
     */
    @Test
    fun testATapOnASleepAlertOpensPilotLight() = runTest {
        val owner = keys.key(chores.host, owner = true, create = true)!!
        val guest = keys.key(guide.host, owner = false, create = true)!!
        val down = """{"v":1,"kind":"down","computer":"Riley’s Mac","apps":["Chores"],"key":"k1","id":"d","at":1760300000}"""
        val up = """{"v":1,"kind":"up","computer":"Riley’s Mac","key":"k1","id":"u","at":1760300600}"""
        for (plain in listOf(down, up)) {
            assertEquals(plain, PushRendering.TapTarget.PilotLight, PushRendering.target(sealing.sealPush(plain, owner), keys.all(), sealing))
            assertNull("no key held", PushRendering.target(sealing.sealPush(plain, sealing.newPushKey()), keys.all(), sealing))
            assertNull("a guest's key", PushRendering.target(sealing.sealPush(plain, guest), keys.all(), sealing))
        }
        assertEquals(PushRendering.TapTarget.App(chores.host, "/today"), PushRendering.target(sealedTap(chores.host), keys.all(), sealing))

        val push = pinning(PinClock())
        var pilotLight = 0
        push.openTap(tapOf(sealing.sealPush(down, owner)), "n1", pilotLight = { pilotLight++ }) { _, _, _ -> fail("an app opened") }
        assertEquals(1, pilotLight)
    }

    private fun tapMessage(host: String) ="""{"v":1,"kind":"app","host":"$host","app":"Chores","title":"Bins","body":"Out by 8.","path":"/today","id":"a","at":1760300000}"""

    /** The sealed message a tap carries, to [host]'s key now. */
    private fun sealedTap(host: String) = sealing.sealPush(tapMessage(host), keys.key(host, owner = true, create = true)!!)

    /** What the tap of [sealed] opens, with the keys of the moment. */
    private fun tapOf(sealed: String): suspend () -> PushRendering.TapTarget? = { PushRendering.target(sealed, keys.all(), sealing) }

    /**
     * A tap racing a change of its host's node: one posted for the old node after the change
     * finished, or tapped while it's under way (the pin not yet the new node's), opens the app's
     * start page, and the key is made anew once.
     */
    @Test
    fun testATapRacingARenewalOpensItsStartPage() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        sealedTap(chores.host)
        push.followNodes(pinStatus("chores" to "n2"), listOf(chores), clock.wipe)
        push.openTap(tapOf(sealedTap(chores.host)), "n1") { _, path, _ -> clock.opened += path }
        assertEquals("changed before the tap", listOf<String?>(null), clock.opened)

        val fresh = sealedTap(chores.host)
        val again = pinStatus("chores" to "n3")
        val (entered, gate) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        val poll = launch {
            push.followNodes(again, listOf(chores)) { app, rekey ->
                entered.complete(Unit)
                gate.await()
                clock.wipe(app, rekey)
            }
        }
        entered.await()
        push.openTap(tapOf(fresh), "n2") { _, path, _ -> clock.opened += path }
        gate.complete(Unit)
        poll.join()
        assertEquals("changing as it was tapped", listOf<String?>(null, null), clock.opened)
        assertEquals("made anew once each time", listOf(chores.host, chores.host), clock.wiped)
    }

    /** Two apps whose nodes are made anew in one read, while a tap's guard reads the node during the first one's wipe: each host is renewed once, and the tap opens its app's start page. */
    @Test
    fun testTwoRenewalsRacingATapRenewEachHostOnce() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        val notes = WebApp("Notes", URI("https://notes.example.ts.net/"), discovered = true)
        val apps = listOf(chores, notes)
        keys.key(chores.host, owner = true, create = true)
        val sealed = sealedTap(notes.host)
        push.followNodes(pinStatus("chores" to "n1", "notes" to "m1"), apps, clock.wipe)
        val renewed = pinStatus("chores" to "n2", "notes" to "m2")
        val (entered, gate) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        val poll = launch {
            push.followNodes(renewed, apps) { app, rekey ->
                if (!entered.isCompleted) {
                    entered.complete(Unit)
                    gate.await()
                }
                clock.wipe(app, rekey)
            }
        }
        entered.await()
        push.openTap({
            push.followNodes(renewed, apps, clock.wipe)
            tapOf(sealed)()
        }, "m1") { _, path, _ -> clock.opened += path }
        gate.complete(Unit)
        poll.join()
        assertEquals("renewing as the guard read", listOf<String?>(null), clock.opened)
        assertEquals("each host renewed once", listOf(chores.host, notes.host), clock.wiped.sorted())
    }

    /** Android only: a read takes its hosts once back from the IO thread, so one that set out before another read's renewal began leaves that host alone. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAReadBackFromTheIOThreadLeavesARenewalUnderWayAlone() = runTest {
        val clock = PinClock()
        val push = pinning(clock, io = StandardTestDispatcher(testScheduler))
        keys.key(chores.host, owner = true, create = true)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        val renewed = pinStatus("chores" to "n2")
        val gate = CompletableDeferred<Unit>()
        val reads = List(2) {
            launch {
                push.followNodes(renewed, listOf(chores)) { app, rekey ->
                    gate.await()
                    clock.wipe(app, rekey)
                }
            }
        }
        runCurrent()
        gate.complete(Unit)
        reads.joinAll()
        assertEquals("renewed once", listOf(chores.host), clock.wiped)
    }

    /** Android only: the tap's message opens on the IO thread, so a renewal that starts meanwhile still sends the tap to its app's start page. */
    @Test
    fun testATapOpensItsStartPageWhenARenewalStartsAsItsMessageOpens() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        val sealed = sealedTap(chores.host)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        val (entered, gate) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        val poll = launch(start = CoroutineStart.LAZY) {
            push.followNodes(pinStatus("chores" to "n2"), listOf(chores)) { app, rekey ->
                entered.complete(Unit)
                gate.await()
                clock.wipe(app, rekey)
            }
        }
        push.openTap({
            poll.start()
            entered.await()
            tapOf(sealed)()
        }, "n1") { _, path, _ -> clock.opened += path }
        gate.complete(Unit)
        poll.join()
        assertEquals("renewing as its message opened", listOf<String?>(null), clock.opened)
        assertEquals(listOf(chores.host), clock.wiped)
    }

    /** A tapped page waiting to open, for the unlock or behind Send feedback, opens at its app's start page once its key is renewed or goes: it was trusted under the key that's gone. */
    @Test
    fun testATappedPageWaitingToOpenGoesWithItsKey() = runTest {
        val clock = PinClock()
        var locked = true
        val pages = mutableListOf<String>()
        val router = Router(isLocked = { locked }, apps = { listOf(chores) }, openPage = { _, url, _ -> pages += url }, now = { 0L })
        val push = pinning(clock, forgetPage = router::forgetPage)
        keys.key(chores.host, owner = true, create = true)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        router.openNotification(chores.host, "/today", "n1")
        locked = false
        router.appsChanged(listOf(chores))
        assertEquals("kept, it opens at its page", listOf("https://chores.example.ts.net/today"), pages)
        locked = true
        router.openNotification(chores.host, "/today", "n1")
        push.followNodes(pinStatus("chores" to "n2"), listOf(chores), clock.wipe)
        locked = false
        router.appsChanged(listOf(chores))
        assertEquals(chores.id, router.openApp.value?.id)
        assertEquals("renewed, at its start page after the unlock", 1, pages.size)
        val held = router.notification(chores.host, "/today", "n2")
        push.reads(pinStatus(), listOf(chores), clock, seconds = 2 * 3_600)
        held()
        assertEquals("dropped, at its start page once Send feedback lets it go", 1, pages.size)
        assertEquals(listOf(chores.host, chores.host), clock.wiped)
    }

    /** Android only: a tap waiting for the unlock goes as [PushRegistration.forget] drops its host, as its app leaves. */
    @Test
    fun testATapWaitingForTheUnlockGoesWhenItsHostIsForgotten() = runTest {
        var locked = true
        val router = Router(isLocked = { locked }, apps = { listOf(chores) }, now = { 0L })
        val push = pinning(PinClock(), forgetPage = router::forgetPage)
        router.openNotification(chores.host, "/today", "n1")
        push.forget(chores, apps = emptyList(), send = false)
        locked = false
        router.appsChanged(listOf(chores))
        assertNull(router.openApp.value)
    }

    /** A renewal cut short, as when its poll is cancelled during its wipe, leaves the old pin saved, so the next read renews again. */
    @Test
    fun testARenewalCutShortComesAgain() = runTest {
        val clock = PinClock()
        val preferences = MemoryStore()
        keys.key(chores.host, owner = true, create = true)
        pinning(clock, preferences).followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        val renewed = pinStatus("chores" to "n2")
        val entered = CompletableDeferred<Unit>()
        val cut = launch {
            pinning(clock, preferences).followNodes(renewed, listOf(chores)) { _, _ ->
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        cut.cancelAndJoin()
        pinning(clock, preferences).followNodes(renewed, listOf(chores), clock.wipe)
        assertEquals("the next read renews", listOf(chores.host), clock.wiped)
    }

    /** Android only: a read cancelled during its first renewal lets go of the hosts it never reached, so the next read renews them. */
    @Test
    fun testACancelledReadLetsGoOfTheHostsItNeverReached() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        val notes = WebApp("Notes", URI("https://notes.example.ts.net/"), discovered = true)
        val apps = listOf(chores, notes)
        keys.key(chores.host, owner = true, create = true)
        keys.key(notes.host, owner = true, create = true)
        push.followNodes(pinStatus("chores" to "n1", "notes" to "m1"), apps, clock.wipe)
        val renewed = pinStatus("chores" to "n2", "notes" to "m2")
        val entered = CompletableDeferred<Unit>()
        val cut = launch {
            push.followNodes(renewed, apps) { _, _ ->
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        cut.cancelAndJoin()
        push.followNodes(renewed, apps, clock.wipe)
        assertEquals("both renewed by the next read", listOf(chores.host, notes.host), clock.wiped.sorted())
    }

    /** A host with no key yet is pinned all the same, so the key it makes later holds to the node listed before it: a node made anew in between renews it. */
    @Test
    fun testAHostIsPinnedBeforeItHasAKey() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        val made = keys.key(chores.host, owner = true, create = true)!!
        push.followNodes(pinStatus("chores" to "n2"), listOf(chores), clock.wipe)
        assertFalse(keys.key(chores.host, owner = true, create = false)!!.contentEquals(made))
        assertEquals(listOf(chores.host), clock.wiped)
    }

    /** A host with no key whose node is made anew loses what the phone kept from the old node, makes no key, and is pinned to the new node, never dropped. */
    @Test
    fun testAnUnkeyedHostsNewNodeClosesPagesAndWipesButNeverDrops() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        assertEquals("changing", emptySet<String>(), push.followNodes(pinStatus("chores" to "n2"), listOf(chores), clock.wipe))
        assertEquals(listOf(chores.host), clock.wiped)
        assertFalse("no key made", keys.has(chores.host))
        assertEquals("n2", push.pinnedNode(chores.host))
        push.reads(pinStatus(), listOf(chores), clock, seconds = 2 * 3_600)
        assertEquals("never dropped", "n2", push.pinnedNode(chores.host))
        assertEquals(listOf(chores.host), clock.wiped)
    }

    /** No page loads from a host's new node while what the phone kept from the old one is still being wiped: from the read on, the host's turn waiting behind another's or not. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAChangeOfNodeHoldsLoadsUntilItsWipeEnds() = runTest {
        val clock = PinClock()
        // The read's hop to IO runs with the test's own, so runCurrent takes the change past it.
        val push = pinning(clock, io = StandardTestDispatcher(testScheduler))
        val notes = WebApp("Notes", URI("https://notes.example.ts.net/"), discovered = true)
        val apps = listOf(chores, notes)
        push.followNodes(pinStatus("chores" to "n1", "notes" to "m1"), apps, clock.wipe)
        val gate = CompletableDeferred<Unit>()
        val change = launch {
            push.followNodes(pinStatus("chores" to "n2", "notes" to "m2"), apps) { app, rekey ->
                gate.await()
                clock.wipe(app, rekey)
            }
        }
        runCurrent()
        val loads = apps.map { app -> async { push.afterNodeChange(app.host); app.host in clock.wiped } }
        runCurrent()
        assertTrue("both held", loads.none { it.isCompleted })
        gate.complete(Unit)
        assertEquals("each after its own wipe", listOf(true, true), loads.awaitAll())
        change.join()
    }

    /**
     * Android only, as only its key reads hop to IO: a changed host whose key goes at any of the change's four hops
     * (the read's keyed filter, change()'s read, renew's read, the rekey), as a [PushRegistration.forget] of its app
     * would take it, is still wiped before its loads go.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAChangedHostWhoseKeyGoesMidwayIsWipedBeforeItsLoads() = runTest {
        for (at in 1..4) {
            val clock = PinClock()
            keys.key(chores.host, owner = true, create = true)
            // IO that takes the key as the read's [at]th hop starts.
            var hops: Int? = null
            val io = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    hops = hops?.plus(1)?.also { if (it == at) keys.delete(chores.host) }
                    block.run()
                }
            }
            val push = pinning(clock, io = io)
            push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
            hops = 0
            val gate = CompletableDeferred<Unit>()
            val change = launch {
                push.followNodes(pinStatus("chores" to "n2"), listOf(chores)) { app, rekey ->
                    gate.await()
                    clock.wipe(app, rekey)
                }
            }
            runCurrent()
            val load = async { push.afterNodeChange(chores.host); chores.host in clock.wiped }
            runCurrent()
            gate.complete(Unit)
            assertTrue("the key went at hop $at, and a load came before the wipe", load.await())
            change.join()
            keys.delete(chores.host)
        }
    }

    /** Hosts changing node at one read have their pages closed at the read, every one before the first wipe: none stays on screen from its old node while it waits its turn. */
    @Test
    fun testHostsChangingAtOneReadCloseTheirPagesAtTheRead() = runTest {
        val clock = PinClock()
        val closed = mutableSetOf<String>()
        val push = pinning(clock, closePages = { closed += it })
        val notes = WebApp("Notes", URI("https://notes.example.ts.net/"), discovered = true)
        val apps = listOf(chores, notes)
        push.followNodes(pinStatus("chores" to "n1", "notes" to "m1"), apps, clock.wipe)
        var closedAtFirstWipe: Set<String>? = null
        push.followNodes(pinStatus("chores" to "n2", "notes" to "m2"), apps) { app, rekey ->
            if (closedAtFirstWipe == null) closedAtFirstWipe = closed.toSet()
            clock.wipe(app, rekey)
        }
        assertEquals(setOf(chores.host, notes.host), closedAtFirstWipe)
        assertEquals(setOf(chores.host, notes.host), clock.wiped.toSet())
    }

    /** A host listed with no stable node ID says nothing of which node it is: no renewal, no hold and no drop, however long. */
    @Test
    fun testANodeWithNoIDChangesNothing() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        val made = keys.key(chores.host, owner = true, create = true)!!
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        assertEquals("never in the hold", setOf(chores.host), push.reads(pinStatus("chores" to ""), listOf(chores), clock, seconds = 2 * 3_600))
        assertArrayEquals(made, keys.key(chores.host, owner = true, create = false))
        assertEquals(emptyList<String>(), clock.wiped)
    }

    /** A tap overtaken by a later one, while its message opens, opens nothing: the later tap opens. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testATapOvertakenByALaterOneOpensNothing() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        val sealed = sealedTap(chores.host)
        push.followNodes(pinStatus("chores" to "n1"), listOf(chores), clock.wipe)
        val gate = CompletableDeferred<Unit>()
        val slow = launch {
            push.openTap({
                gate.await()
                tapOf(sealed)()
            }, "n1") { _, path, _ -> clock.opened += "overtaken $path" }
        }
        runCurrent()
        push.openTap(tapOf(sealed), "n1") { _, path, _ -> clock.opened += path }
        gate.complete(Unit)
        slow.join()
        assertEquals("the later tap opens, the overtaken one doesn't", listOf<String?>("/today"), clock.opened)
    }

    /**
     * A read of an app's node reaches the pins, through the status each poll hands NodeManager: the host of each app the node serves is pinned.
     * The test sets [NodeManager.onStatus] as AppModel does, since AppModel builds the Go core, so AppModel's own wiring stays untested here.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAPollReachesTheNodePins() = runTest {
        val clients = FakeClients()
        val nodes = NodeManager(
            clients, MemoryStore(), MembershipStore(File(temp.root, "Ovenlight").apply { mkdirs() }), File(temp.root, "tailscale"),
            backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, {},
        )
        val clock = PinClock()
        val preferences = MemoryStore()
        val push = PushRegistration(keys, preferences, nodes, CoroutineScope(Dispatchers.Unconfined), notices, FakeAddress(), { emptyList() }, now = { clock.now }, io = StandardTestDispatcher(testScheduler))
        val polled = CompletableDeferred<Unit>()
        nodes.onStatus = { _, status ->
            push.followNodes(status, listOf(chores), clock.wipe)
            polled.complete(Unit)
        }
        clients.status[Membership.ownerID] = pinJSON("chores" to "n1")
        nodes.owner.start()
        polled.await()
        assertTrue(preferences.getString(PushRegistration.PINS_KEY).orEmpty().contains(""""${chores.host}":{"id":"n1""""))
    }

    /** An app added by its address follows the same rule on the network's suffix, and one on another network is never held to this one's peers. */
    @Test
    fun testAnAppAddedByAddressFollowsTheSameRule() = runTest {
        val clock = PinClock()
        val push = pinning(clock)
        val added = WebApp("Notes", URI("https://notes.example.ts.net/"))
        val elsewhere = WebApp("Wiki", URI("https://wiki.elsewhere.ts.net/"))
        val old = keys.key(added.host, owner = true, create = true)!!
        keys.key(elsewhere.host, owner = true, create = true)
        push.followNodes(pinStatus("notes" to "n1"), listOf(added, elsewhere), clock.wipe)
        push.followNodes(pinStatus("notes" to "n2"), listOf(added, elsewhere), clock.wipe)
        assertFalse(keys.key(added.host, owner = true, create = false)!!.contentEquals(old))
        push.reads(pinStatus("notes" to "n2"), listOf(added, elsewhere), clock, seconds = 2 * 3_600)
        assertTrue("off the network's suffix", keys.has(elsewhere.host))
        assertEquals(listOf(added.host), clock.wiped)
    }

    private val chores = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
    private val guide = WebApp("House Guide", URI("https://guide.other.ts.net/"), membershipID = "m1", sharedBy = "Riley")

    /** A registration whose relay is [relay], which brings each claim's challenge back to it as FCM would. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.granting(
        relay: FakeRelay,
        preferences: KeyValueStore = MemoryStore(),
        keys: PushKeys = this@PushTests.keys,
        now: () -> Instant = Instant::now,
        address: PushAddress = FakeAddress(),
    ): PushRegistration {
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        val push = PushRegistration(
            keys, preferences, nodes, backgroundScope, notices, address, { emptyList() }, now = now, io = StandardTestDispatcher(testScheduler),
            relaySession = relay.session,
        )
        relay.challenge = { backgroundScope.launch { push.answerClaim(it) } }
        return push
    }

    /** The registration [app]'s connector is owed now, read as JSON. */
    private fun PushRegistration.registered(app: WebApp) = json(due(app)!!.first)

    /** The secret of the relay's last claim answer, as its text. */
    private val FakeRelay.secret get() = (puts.last { it["newSecret"] != null }["newSecret"] as JsonPrimitive).content

    /** The set of [keys]' grants, hashed with the secret of the relay's last claim answer. */
    private fun FakeRelay.grants(vararg keys: ByteArray) = JsonArray(keys.map { PushRegistration.grantHash(it, secret) }.sorted().map(::JsonPrimitive))

    private fun FakeRelay.requests() = calls.map { "${it.method} ${it.path}" }

    private val FakeRelay.Call.seq get() = (body["seq"] as JsonPrimitive).content.toInt()

    /** A ticket as the relay makes one, 22 base64url characters: one for each [seq] here. */
    private fun ticket(seq: Int) = "tk" + "A".repeat(18) + (seq % 100).toString().padStart(2, '0')

    /** The relay as it answers once it hands out tickets: a PUT's 200 carries [ticket] of its seq. */
    private fun FakeRelay.ticketing() {
        answer = { if (it.method == "PUT") FetchResponse(200, """{"seq":${it.seq},"ticket":"${ticket(it.seq)}"}""".toByteArray()) else honest(it) }
    }

    /** Chores' computer has Pilot Light, its claim goes, and the challenge it brought is answered. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.bound(relay: FakeRelay, keys: PushKeys = this@PushTests.keys): PushRegistration {
        val push = granting(relay, keys = keys)
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        assertNotNull("not bound", keys.binding().getOrThrow()!!.secret)
        return push
    }

    /** The binding as if the relay last took no grants, holding [ticket], and the PUT that follows. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.putAgain(push: PushRegistration, ticket: String?) {
        assertTrue(keys.bind(keys.binding().getOrThrow()!!.copy(grants = emptyList(), ticket = ticket)))
        push.updateGrants()
        runCurrent()
    }

    /**
     * A connector gets the address and the grant only once the relay has confirmed a set that
     * holds the grant: before, a push it sent would only be refused.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testDueWithholdsTheAddressAndGrantUntilTheRelayConfirms() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        val key = keys.key(chores.host, owner = true, create = true)!!
        relay.answer = { if (it.method == "PUT") FetchResponse(500) else relay.honest(it) }
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        assertEquals(FakeAddress.fid(1), push.fcmAddress)
        assertEquals("claimed, and its challenge answered", listOf("POST /v1/phone/claim", "PUT /v1/phone"), relay.requests())
        assertNull("the relay didn't confirm the answer", push.registered(chores)["to"])
        assertNull(push.registered(chores)["grant"])

        relay.answer = relay::honest
        push.cameToFront()
        runCurrent()
        val bound = push.registered(chores)
        assertEquals(PushRegistration.to(FakeAddress.fid(1)), bound["to"])
        assertEquals(JsonPrimitive(PushRegistration.grant(key)), bound["grant"])
        val answer = relay.puts.last()
        assertEquals("its challenge answered again", JsonPrimitive("c1"), answer["c"])
        assertEquals(relay.grants(key), answer["grants"])
        assertEquals(PushRegistration.to(FakeAddress.fid(1)), answer["to"])
        assertNull(answer["secret"])

        // Another app's grant waits for a set that holds it.
        keys.key(guide.host, owner = false, create = true)!!
        relay.answer = { if (it.method == "PUT") FetchResponse(503) else relay.honest(it) }
        push.replied(guide.host, push = true, notifies = true)
        runCurrent()
        assertNull("the relay didn't confirm the set with its grant", push.registered(guide)["to"])
        assertNull(push.registered(guide)["grant"])
        assertEquals("the grant it confirmed still goes", JsonPrimitive(PushRegistration.grant(key)), push.registered(chores)["grant"])
        relay.answer = relay::honest
        push.updateGrants()
        runCurrent()
        assertEquals(PushRegistration.to(FakeAddress.fid(1)), push.registered(guide)["to"])
    }

    /**
     * Removing an app takes its grant from the relay at once, though its computer is asleep:
     * it would otherwise go on reaching this phone until it hears.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testForgetPutsTheSmallerSetWithNoComputerReachable() = runTest {
        val relay = FakeRelay()
        val preferences = MemoryStore()
        val push = granting(relay, preferences)
        keys.key(chores.host, owner = true, create = true)!!
        val guideKey = keys.key(guide.host, owner = false, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        // Another app wants the address too, so it stays.
        push.replied(guide.host, push = true, notifies = true)
        runCurrent()
        val secret = relay.puts.single()["newSecret"]
        push.forget(chores, apps = listOf(guide))
        runCurrent()
        val sent = relay.puts.drop(1)
        assertEquals(1, sent.size)
        assertEquals(relay.grants(guideKey), sent[0]["grants"])
        assertEquals(secret, sent[0]["secret"])
        assertEquals(JsonPrimitive(2), sent[0]["seq"])
        assertNull(sent[0]["c"])
        assertNotNull("its computer was reached", preferences.getString(PushRegistration.PENDING_KEY)?.let { json(it)[chores.host] })
    }

    /** Sign Out takes the grants of the apps found on the owner's computers from the relay before it's done, and leaves the rest. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testSignOutPutsTheSmallerSet() = runTest {
        val relay = FakeRelay()
        val rig = ownerRig("coach.tailabc123.ts.net", removalsWait = 2_000, relay = relay)
        rig.clients.respond = { FetchResponse(200, "{}".toByteArray()) }
        val own = keys.key(PushKeys.SELF_HOST, owner = false, create = true)!!
        val guideKey = keys.key(guide.host, owner = false, create = true)!!
        rig.push.replied(rig.apps[0].host, push = true, notifies = true)
        // A guest's app, which keeps the address.
        rig.push.replied(guide.host, push = true)
        runCurrent()
        assertEquals(relay.grants(own, guideKey, keys.key(rig.apps[0].host, owner = true, create = false)!!), relay.puts.last()["grants"])
        rig.push.ownerSigningOut(rig.apps)
        assertEquals("the Sign Out ended before its PUT", relay.grants(own, guideKey), relay.puts.last()["grants"])
    }

    /**
     * An app removed while Keystore refuses its key, in a refusal that may pass, is owed its
     * removal at once, and its key stays: once the keys read, the next return to the
     * front puts the smaller set, tells its connector to forget this phone, and deletes the key.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARemovalDuringAKeyReadFailureGoesOnceReadsRecover() = runTest {
        unreadAtFirst { rig, coach -> rig.push.forget(coach, apps = emptyList()).joinAll() }
    }

    /** As [testARemovalDuringAKeyReadFailureGoesOnceReadsRecover], for an app a Sign Out forgets. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testASignOutDuringAKeyReadFailureGoesOnceReadsRecover() = runTest {
        unreadAtFirst { rig, _ -> rig.push.ownerSigningOut(rig.apps) }
    }

    /**
     * The owner's app, with Pilot Light and its grant in the set beside a guest's app, [removed]
     * while no key reads, then the keys reading again before a return to the front.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.unreadAtFirst(removed: suspend (OwnerRig, WebApp) -> Unit) {
        val seal = FlakySeal()
        val keys = PushKeys(File(temp.root, "flaky.json"), seal, sealing)
        val relay = FakeRelay()
        val rig = ownerRig("coach.tailabc123.ts.net", removalsWait = 2_000, relay = relay, keys = keys)
        val coach = rig.apps.single()
        val removals = mutableListOf<String>()
        rig.clients.respond = { request ->
            okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8().takeIf { "remove" in it }?.let { removals += it }
            FetchResponse(200, "{}".toByteArray())
        }
        val own = keys.key(PushKeys.SELF_HOST, owner = false, create = true)!!
        val key = keys.key(coach.host, owner = true, create = false)!!
        val guideKey = keys.key(guide.host, owner = false, create = true)!!
        rig.push.replied(coach.host, push = true, notifies = true)
        // A guest's app, which keeps the address.
        rig.push.replied(guide.host, push = true)
        runCurrent()
        assertEquals(relay.grants(own, guideKey, key), relay.puts.last()["grants"])
        val puts = relay.puts.size

        // Keystore busy: not a refusal that says the key is broken.
        seal.failure = GeneralSecurityException("Keystore busy")
        removed(rig, coach)
        rig.push.cameToFront()
        runCurrent()
        val owed = rig.preferences.getString(PushRegistration.PENDING_KEY)?.let { json(it)[coach.host] }
        assertNotNull("its removal is owed from the start", owed)
        assertEquals("nothing went unread", listOf<String>(), removals)
        assertEquals("no set went unread", puts, relay.puts.size)
        // The app added again through a new membership, which would register the key the removal is waiting for.
        rig.push.registerIfDue(coach.copy(membershipID = "again")) { fail("a registration while its host's removal waits for its key"); null }

        seal.failure = null
        assertArrayEquals("the key stays until its removal is made", key, keys.key(coach.host, owner = true, create = false))
        rig.push.cameToFront()
        until("the removal went and the smaller set") { removals.isNotEmpty() && relay.puts.size > puts }
        assertEquals(relay.grants(own, guideKey), relay.puts.last()["grants"])
        assertEquals(listOf(PushRegistration.removal(keys.publicKey(key))), removals)
        assertNull("the key went", keys.key(coach.host, owner = true, create = false))
        assertNull("its connector answered", rig.preferences.getString(PushRegistration.PENDING_KEY)?.let { json(it)[coach.host] })
    }

    /**
     * The relay's challenge comes as an FCM data message, which Firebase hands over with
     * Ovenlight in front or not, in a process the message may have started: it's answered from
     * what this phone keeps, while there's no binding for its address. Once bound, a challenge
     * puts the set once ([testAChallengeWhileBoundPutsOnce]).
     */
    @Test
    fun testAChallengeIsAnsweredWhileUnboundInTheBackgroundToo() = runTest {
        val relay = FakeRelay()
        val preferences = MemoryStore()
        val key = keys.key(chores.host, owner = true, create = true)!!
        // What an earlier process kept: Firebase's address, and the connector's reply.
        preferences.putString(PushRegistration.ADDRESS_KEY, FakeAddress.fid(1))
        preferences.putString(PushRegistration.WANTED_KEY, """["${chores.host}"]""")
        preferences.putString(PushRegistration.NOTIFIES_KEY, """["${chores.host}"]""")
        val push = granting(relay, preferences)
        val delivery = PushDelivery({ keys.all() }, sealing, notices, PushSeen(MemoryStore()), { true }, answerClaim = push::answerClaim) { fail("a wake") }
        delivery.receive(mapOf(PushRegistration.CLAIM_FIELD to "c1"))
        val body = relay.puts.single()
        assertEquals(PushRegistration.to(FakeAddress.fid(1)), body["to"])
        assertEquals(JsonPrimitive("c1"), body["c"])
        assertEquals(JsonPrimitive(1), body["seq"])
        assertEquals(32, Base64.getUrlDecoder().decode((body["newSecret"] as JsonPrimitive).content).size)
        assertNull(body["secret"])
        assertEquals(relay.grants(key), body["grants"])
        assertEquals(JsonPrimitive(PushRegistration.grant(key)), push.registered(chores)["grant"])

        delivery.receive(mapOf(PushRegistration.CLAIM_FIELD to "c2"))
        assertEquals("a challenge while bound doesn't put once", 2, relay.calls.size)
        assertEquals(JsonPrimitive(keys.binding().getOrThrow()!!.secret), relay.puts.last()["secret"])
        assertNull("a challenge answered while bound", relay.puts.last()["c"])
    }

    /** A PUT the relay finds stale (409) goes again above the seq it answers, with the secret. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testA409RetriesAboveTheStoredSeq() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        relay.answer = {
            if (it.method == "PUT" && it.body["secret"] != null && it.seq <= 7) FetchResponse(409, """{"error":"The relay holds this seq or a later one.","code":"stale","seq":7}""".toByteArray()) else relay.honest(it)
        }
        keys.key(guide.host, owner = false, create = true)!!
        push.replied(guide.host, push = false, notifies = true)
        runCurrent()
        val secret = relay.puts[0]["newSecret"]
        val updates = relay.calls.filter { it.method == "PUT" }.drop(1)
        assertEquals(listOf(2, 8), updates.map { it.seq })
        assertEquals(listOf(secret, secret), updates.map { it.body["secret"] })
        push.forget(guide, apps = listOf(chores))
        runCurrent()
        assertEquals("the next goes above the seq the relay took", 9, relay.calls.last().seq)
    }

    /**
     * A seq the relay answers outside its own rule for one, a whole number from 0 through
     * 2^53 - 1, is no seq: a 409 with one keeps the seq held, a 200 with one keeps the seq that
     * went, and the next PUT goes above it. The rule's ends are the line: 2^53 and -1 are none,
     * and 2^53 - 1 is kept.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testASeqTheRelayWouldRefuseIsNone() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        val past = """{"seq":9223372036854775807}""".toByteArray()
        relay.answer = { if (it.method == "PUT") FetchResponse(409, past) else relay.honest(it) }
        keys.key(guide.host, owner = false, create = true)!!
        push.replied(guide.host, push = false, notifies = true)
        runCurrent()
        assertEquals("the 409's seq was kept", 1L, keys.binding().getOrThrow()!!.seq)
        relay.answer = { if (it.method == "PUT") FetchResponse(200, past) else relay.honest(it) }
        push.updateGrants()
        runCurrent()
        assertEquals("the 200's seq was kept", 2L, keys.binding().getOrThrow()!!.seq)
        relay.answer = relay::honest
        push.forget(guide, apps = listOf(chores))
        runCurrent()
        assertEquals(listOf(2, 2, 3), relay.calls.filter { it.method == "PUT" }.drop(1).map { it.seq })
        fun answer(seq: String) {
            relay.answer = { if (it.method == "PUT") FetchResponse(200, """{"seq":$seq}""".toByteArray()) else relay.honest(it) }
        }
        answer("9007199254740992")
        keys.key(guide.host, owner = false, create = true)!!
        push.replied(guide.host, push = false, notifies = true)
        runCurrent()
        assertEquals("a 200's seq of 2^53 was kept", 4L, keys.binding().getOrThrow()!!.seq)
        answer("-1")
        push.forget(guide, apps = listOf(chores))
        runCurrent()
        assertEquals("a 200's seq of -1 was kept", 5L, keys.binding().getOrThrow()!!.seq)
        answer("9007199254740991")
        keys.key(guide.host, owner = false, create = true)!!
        push.replied(guide.host, push = false, notifies = true)
        runCurrent()
        assertEquals("a 200's seq of 2^53 - 1 wasn't kept", 9007199254740991L, keys.binding().getOrThrow()!!.seq)
    }

    /**
     * Each PUT's 200, the claim's answer's and a later one's, carries the relay's ticket for the
     * secret, and the binding keeps the latest.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testTheTicketIsKeptFromEach200() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        relay.ticketing()
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        assertEquals("not kept from the claim's answer", ticket(1), keys.binding().getOrThrow()!!.ticket)
        keys.key(guide.host, owner = false, create = true)!!
        push.replied(guide.host, push = false, notifies = true)
        runCurrent()
        assertEquals("not kept from the later PUT", ticket(2), keys.binding().getOrThrow()!!.ticket)
    }

    /** A PUT under the secret sends the ticket the binding holds beside it, and none while it holds none. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testTheTicketGoesBesideTheSecretOnlyWhenHeld() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        putAgain(push, null)
        assertEquals(2, relay.puts.size)
        assertFalse("a ticket sent with none held", "ticket" in relay.puts.last())
        putAgain(push, ticket(7))
        assertEquals(3, relay.puts.size)
        assertEquals(JsonPrimitive(ticket(7)), relay.puts.last()["ticket"])
        assertEquals(JsonPrimitive(relay.secret), relay.puts.last()["secret"])
    }

    /** Only a PUT under the secret carries the ticket: a claim, a claim's answer and a DELETE never do, even from a binding that holds one. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAClaimItsAnswerAndADeleteNeverCarryTheTicket() = runTest {
        val relay = FakeRelay()
        assertTrue(keys.bind(PushKeys.Binding(FakeAddress.fid(1), retired = listOf(PushKeys.Retired(FakeAddress.fid(2), "s")), ticket = ticket(7))))
        relay.answer = { if (it.method in setOf("DELETE", "PUT")) FetchResponse(503) else relay.honest(it) }
        // Firebase's address is the binding's from the start, so the binding stands.
        val push = granting(relay, MemoryStore().apply { putString(PushRegistration.ADDRESS_KEY, FakeAddress.fid(1)) })
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        assertEquals(setOf("DELETE", "POST", "PUT"), relay.calls.map { it.method }.toSet())
        assertEquals("a ticket sent", listOf<String>(), relay.calls.filter { "ticket" in it.body }.map { it.method })
        assertEquals(JsonPrimitive("c1"), relay.puts.last()["c"])
        // Only a 200 sets a ticket, so one still held went with every call.
        assertEquals("the ticket was gone before the calls", ticket(7), keys.binding().getOrThrow()!!.ticket)
    }

    /**
     * A 200 with no ticket leaves none held, as from a relay before tickets, and so does one not in
     * the relay's shape, 22 base64url characters: shorter, longer, with another character, or not
     * a string.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testATicketNotInTheRelaysShapeIsNone() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        val tail = "A".repeat(20)
        val answers = listOf(
            "none" to "", "too short" to ""","ticket":"${tail}a"""", "too long" to ""","ticket":"${tail}abc"""",
            "a plus" to ""","ticket":"${tail}a+"""", "padded" to ""","ticket":"${tail}a="""",
            "a number" to ""","ticket":1234567890123456789012""",
        )
        val kept = answers.filter { (_, field) ->
            relay.answer = { if (it.method == "PUT") FetchResponse(200, """{"seq":${it.seq}$field}""".toByteArray()) else relay.honest(it) }
            putAgain(push, ticket(7))
            keys.binding().getOrThrow()!!.ticket != null
        }.map { it.first }
        assertEquals(1 + answers.size, relay.puts.size)
        assertEquals("taken as a ticket", listOf<String>(), kept)
    }

    /** A 409 keeps the ticket, and each PUT that goes again above the relay's seq carries it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAConflictKeepsTheTicket() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        relay.answer = { if (it.method == "PUT") FetchResponse(409, """{"seq":${it.seq}}""".toByteArray()) else relay.honest(it) }
        putAgain(push, ticket(7))
        assertEquals(List(4) { JsonPrimitive(ticket(7)) }, relay.puts.drop(1).map { it["ticket"] })
        assertEquals("lost at a 409", ticket(7), keys.binding().getOrThrow()!!.ticket)
    }

    /** A 401 says the relay holds no binding for the secret, and the ticket goes with it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testA401LosesTheTicket() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        relay.ticketing()
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        assertNotNull(keys.binding().getOrThrow()!!.ticket)
        relay.answer = { if (it.method == "PUT") FetchResponse(401, "{}".toByteArray()) else relay.honest(it) }
        relay.challenge = {}
        keys.key(guide.host, owner = false, create = true)!!
        push.replied(guide.host, push = false, notifies = true)
        runCurrent()
        val binding = keys.binding().getOrThrow()!!
        assertNull("the binding wasn't dropped", binding.secret)
        assertNull("kept past a 401", binding.ticket)
    }

    /** A new address starts a new binding, and the old address's ticket goes with the old one. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testANewAddressLosesTheTicket() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        relay.ticketing()
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        assertNotNull(keys.binding().getOrThrow()!!.ticket)
        relay.challenge = {}
        push.addressChanged(FakeAddress.fid(2))
        runCurrent()
        val binding = keys.binding().getOrThrow()!!
        assertEquals(FakeAddress.fid(2), binding.to)
        assertNull("kept for the new address", binding.ticket)
    }

    /** A binding saved before tickets, with no ticket in it, still reads, holding none. */
    @Test
    fun testABindingSavedWithoutATicketStillReads() {
        val folder = temp.newFolder()
        val seal = KeySeal.random()
        val keys = PushKeys(File(folder, "push-keys.json"), seal, sealing)
        val saved = """{"to":"${FakeAddress.fid(1)}","secret":"s","seq":3,"grants":["g"],"confirmed":0,"challenged":0,"retired":[]}"""
        File(folder, "push-binding.json").writeBytes(seal.seal(saved.toByteArray(), "relay binding"))
        assertEquals(PushKeys.Binding(FakeAddress.fid(1), "s", seq = 3, grants = listOf("g")), keys.binding().getOrThrow())
    }

    /**
     * A challenge while bound says the relay found the address unbound, as when it lost the row:
     * one PUT goes at once under the secret, beside its ticket, though the set is as the relay
     * last took it.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAChallengeWhileBoundPutsOnce() = runTest {
        val relay = FakeRelay()
        relay.ticketing()
        val push = bound(relay)
        val before = relay.calls.size
        push.answerClaim("c5")
        assertEquals(listOf("PUT"), relay.calls.drop(before).map { it.method })
        val put = relay.puts.last()
        assertEquals(JsonPrimitive(keys.binding().getOrThrow()!!.secret), put["secret"])
        assertEquals(JsonPrimitive(ticket(1)), put["ticket"])
        assertNull("the challenge sent with no 401", put["c"])
    }

    /** A 200 to that PUT says the relay holds the binding: it stays as it was, with its ticket, the challenge kept nowhere, and the next sync puts nothing. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAChallengesPut200KeepsTheBinding() = runTest {
        val relay = FakeRelay()
        relay.ticketing()
        val push = bound(relay)
        val held = keys.binding().getOrThrow()!!
        relay.answer = { if (it.method == "PUT") FetchResponse(200, """{"seq":${it.seq},"ticket":"${ticket(1)}"}""".toByteArray()) else relay.honest(it) }
        push.answerClaim("c5")
        val after = keys.binding().getOrThrow()!!
        assertEquals(held.seq + 1, after.seq)
        assertEquals("the binding changed", held, after.copy(seq = held.seq, confirmed = held.confirmed))
        val before = relay.puts.size
        push.updateGrants()
        runCurrent()
        assertEquals("the challenge still held", before, relay.puts.size)
    }

    /**
     * A 401 to that PUT says the relay lost the row: the binding resets, and the challenge held
     * for it binds the address again with a new secret and the ticket that answer brings, with
     * no claim of this phone's.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testA401ToAChallengesPutAnswersTheChallenge() = runTest {
        val relay = FakeRelay()
        val push = bound(relay)
        val old = keys.binding().getOrThrow()!!.secret
        relay.challenge = {}
        relay.answer = {
            when {
                it.method != "PUT" -> relay.honest(it)
                "secret" in it.body -> FetchResponse(401, "{}".toByteArray())
                else -> FetchResponse(200, """{"seq":${it.seq},"ticket":"${ticket(9)}"}""".toByteArray())
            }
        }
        val before = relay.calls.size
        push.answerClaim("c5")
        val sent = relay.calls.drop(before)
        assertEquals("a claim of its own", listOf("/v1/phone", "/v1/phone"), sent.map { it.path })
        val answer = sent.last().body
        assertEquals(JsonPrimitive("c5"), answer["c"])
        val secret = (answer["newSecret"] as JsonPrimitive).content
        assertNotEquals(old, secret)
        val binding = keys.binding().getOrThrow()!!
        assertEquals("not bound again", secret, binding.secret)
        assertEquals(ticket(9), binding.ticket)
    }

    /** The 401 tells no computer before the held challenge's answer, which the relay takes: the binding stands until then, and after it each registration is as it was, so none is due. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testA401ToAChallengesPutTellsNoComputerWhenItsAnswerIsTaken() = runTest {
        val relay = FakeRelay()
        val push = bound(relay)
        val posted = mutableListOf<JsonObject>()
        val send: Send = { request ->
            posted += json(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            FetchResponse(200, """{"push":true,"notifies":true}""".toByteArray())
        }
        push.registerIfDue(chores) { send }
        runCurrent()
        assertEquals("sent already", 1, posted.size)
        var bound: Boolean? = null
        relay.challenge = {}
        relay.answer = {
            when {
                it.method != "PUT" -> relay.honest(it)
                "secret" in it.body -> FetchResponse(401, "{}".toByteArray())
                else -> FetchResponse(200, """{"seq":${it.seq}}""".toByteArray()).also { bound = keys.binding().getOrThrow()!!.secret != null }
            }
        }
        push.answerClaim("c5")
        assertEquals("the binding went before the answer", true, bound)
        assertNotNull("not bound again", keys.binding().getOrThrow()!!.secret)
        push.registerIfDue(chores) { send }
        runCurrent()
        assertEquals("a registration though the answer was taken", 1, posted.size)
    }

    /** An answer to the held challenge that fails claims as before, once: the relay no longer took the challenge (401), or the answer didn't get through. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAFailedAnswerToTheHeldChallengeClaims() = runTest {
        for (status in listOf(401, 503)) {
            val relay = FakeRelay()
            val keys = PushKeys(File(temp.newFolder(), "push-keys.json"), KeySeal.random(), sealing)
            val push = bound(relay, keys)
            relay.challenge = {}
            relay.answer = { if (it.method == "PUT") FetchResponse(if ("secret" in it.body) 401 else status, "{}".toByteArray()) else relay.honest(it) }
            val before = relay.calls.size
            push.answerClaim("c5")
            assertEquals("$status", listOf("/v1/phone", "/v1/phone", "/v1/phone/claim"), relay.calls.drop(before).map { it.path })
            assertNull("$status", keys.binding().getOrThrow()!!.secret)
        }
    }

    /** A phone that allows nothing sends nothing for a challenge while bound, as before. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAChallengeToAPhoneThatAllowsNothingDoesNothing() = runTest {
        val relay = FakeRelay()
        val push = bound(relay)
        val held = keys.binding().getOrThrow()
        assertTrue(keys.delete(chores.host))
        val before = relay.calls.size
        push.answerClaim("c5")
        assertEquals("a relay step with nothing allowed", before, relay.calls.size)
        assertEquals(held, keys.binding().getOrThrow())
    }

    /** A second challenge while the first one's PUT is on its way starts no PUT of its own. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testASecondChallengeDuringItsPutMakesNoSecondPut() = runTest {
        val relay = FakeRelay()
        val push = bound(relay)
        val before = relay.puts.size
        val hold = CompletableDeferred<Unit>()
        relay.hold = hold
        backgroundScope.launch { push.answerClaim("c5") }
        runCurrent()
        assertEquals("the first challenge's PUT", before + 1, relay.puts.size)
        backgroundScope.launch { push.answerClaim("c6") }
        runCurrent()
        relay.hold = null
        hold.complete(Unit)
        runCurrent()
        assertEquals(before + 1, relay.puts.size)
    }

    /** A challenge that comes while a heal whose answer was refused claims again is answered, as any while unbound. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAChallengeWhileARefusedHealClaimsIsAnswered() = runTest {
        val relay = FakeRelay()
        val push = bound(relay)
        val claiming = CompletableDeferred<Unit>()
        relay.challenge = {}
        relay.answer = {
            when {
                it.method != "PUT" -> relay.honest(it)
                "secret" in it.body -> FetchResponse(401, "{}".toByteArray())
                it.body["c"] == JsonPrimitive("c5") -> FetchResponse(401, "{}".toByteArray()).also { relay.hold = claiming }
                else -> FetchResponse(200, """{"seq":${it.seq}}""".toByteArray())
            }
        }
        backgroundScope.launch { push.answerClaim("c5") }
        runCurrent()
        assertEquals("not claiming", "/v1/phone/claim", relay.calls.last().path)
        assertNull(keys.binding().getOrThrow()!!.secret)
        backgroundScope.launch { push.answerClaim("c7") }
        runCurrent()
        relay.hold = null
        claiming.complete(Unit)
        runCurrent()
        assertEquals("not answered", JsonPrimitive("c7"), relay.puts.last()["c"])
        assertNotNull("not bound", keys.binding().getOrThrow()!!.secret)
    }

    /**
     * The grant is HKDF-SHA256 of the app's push key's raw bytes, and its hash the SHA-256 of
     * the SHA-256 of its 16 bytes and the SHA-256 of the phone's secret's 32 bytes, as the
     * relay, the connector and the iPhone app derive them (docs/protocol.md).
     */
    @Test
    fun testTheGrantMatchesTheSharedVector() {
        val key = ByteArray(32) { (it + 1).toByte() }
        val secret = ByteArray(32) { (it + 0x21).toByte() }
        val base64URL = Base64.getUrlEncoder().withoutPadding()
        fun sha256(data: ByteArray) = base64URL.encodeToString(MessageDigest.getInstance("SHA-256").digest(data))
        val grant = PushRegistration.grant(key)
        assertEquals("EuthPyuOWDx37c7miVWazQ", grant)
        assertEquals("ppvViaEq3gAX69a0dnhvq2snmSIRgJ_23hKYdtCQnN0", sha256(Base64.getUrlDecoder().decode(grant)))
        assertEquals("ISIjJCUmJygpKissLS4vMDEyMzQ1Njc4OTo7PD0-P0A", base64URL.encodeToString(secret))
        assertEquals("fu5YAN3NOzzJ_QR4Mc2FNuPD9X9E10b1FdqT8EjunpE", sha256(secret))
        assertEquals("yFER6D2F8h37TRCO9VCZV46XfixsGqwnzoA2Ev2CdNI", PushRegistration.grantHash(key, base64URL.encodeToString(secret)))
    }

    /**
     * A guest's app that only takes copies, with its notifications off, still gets the address
     * for its wakes, so its grant is in the set: a wake sent without it would come back
     * not_allowed.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testACopiesOnlyRegistrationsHostIsInTheGrantSet() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        val key = keys.key(guide.host, owner = false, create = true)!!
        push.setOn(false, guide)
        push.replied(guide.host, push = true, notifies = false)
        runCurrent()
        assertEquals(relay.grants(key), relay.puts.single()["grants"])
        val registered = push.registered(guide)
        assertEquals(JsonPrimitive(false), registered["alerts"])
        assertEquals(PushRegistration.to(FakeAddress.fid(1)), registered["to"])
        assertEquals(JsonPrimitive(PushRegistration.grant(key)), registered["grant"])
    }

    /**
     * Android: an uninstall takes the app's files and the Keystore key they're sealed under, so
     * all an earlier install can leave is a binding that won't open. It counts as none, and the
     * address is claimed afresh.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testABindingLeftFromAnEarlierInstallGoes() = runTest {
        val earlier = PushKeys(File(temp.root, "push-keys.json"), KeySeal.random(), sealing)
        assertTrue(earlier.bind(PushKeys.Binding(FakeAddress.fid(1), "secret", seq = 3, grants = listOf("gh"))))
        assertNull("it opens under its own Keystore key only, and one that won't is none", keys.binding().getOrThrow())
        val relay = FakeRelay()
        val push = granting(relay)
        relay.challenge = {}
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        assertEquals(listOf("POST /v1/phone/claim"), relay.requests())
        assertNull(push.registered(chores)["to"])
    }

    /**
     * A 401 says the relay holds no binding for this secret: each app registers again without the
     * address, so connectors lose it, and the address is claimed again.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testA401ClaimsAgain() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        val posted = mutableListOf<JsonObject>()
        val send: Send = { request ->
            posted += json(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            FetchResponse(200, """{"push":true,"notifies":true}""".toByteArray())
        }
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        push.registerIfDue(chores) { send }
        runCurrent()
        assertNotNull(posted.single()["to"])
        push.cameToFront()
        runCurrent()
        relay.answer = { if (it.method == "PUT") FetchResponse(401, "{}".toByteArray()) else relay.honest(it) }
        relay.challenge = {}
        val before = relay.calls.size
        keys.key(guide.host, owner = false, create = true)!!
        push.replied(guide.host, push = false, notifies = true)
        runCurrent()
        assertEquals(listOf("PUT /v1/phone", "POST /v1/phone/claim"), relay.requests().drop(before))
        assertEquals(JsonObject(mapOf("to" to PushRegistration.to(FakeAddress.fid(1)))), relay.calls.last().body)
        push.registerIfDue(chores) { send }
        runCurrent()
        assertEquals("registered again", 2, posted.size)
        assertNull("without the address", posted.last()["to"])
        assertEquals("one claim for this return to the front", 2, relay.calls.size - before)
    }

    /**
     * A rebind while no computer was heard, as in the background, registers each app again: a
     * connector may have dropped the address when the relay lost the row, with nothing to see
     * in the registration, which is the same as before.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARebindRegistersAgain() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        val posted = mutableListOf<JsonObject>()
        val send: Send = { request ->
            posted += json(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            FetchResponse(200, """{"push":true,"notifies":true}""".toByteArray())
        }
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        push.registerIfDue(chores) { send }
        runCurrent()
        val registered = posted.single()
        // The relay lost the row: the next PUT gets a 401, and the claim's challenge is answered.
        var lost = true
        relay.answer = { if (it.method == "PUT" && it.body["secret"] != null && lost) FetchResponse(401, "{}".toByteArray()).also { lost = false } else relay.honest(it) }
        keys.key(guide.host, owner = false, create = true)!!
        push.replied(guide.host, push = false, notifies = true)
        runCurrent()
        assertEquals(listOf("PUT /v1/phone", "POST /v1/phone/claim", "PUT /v1/phone"), relay.requests().takeLast(3))
        push.registerIfDue(chores) { send }
        runCurrent()
        assertEquals("registered again", 2, posted.size)
        assertEquals("with the address, as before", registered, posted.last())
    }

    /** A new address (Firebase's token or installation ID) unbinds the old one with its secret, best effort, and claims the new one. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testANewTokenUnbindsTheOldAddressAndClaimsTheNew() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        val secret = relay.puts.single()["newSecret"]!!
        relay.challenge = {}
        val before = relay.calls.size
        push.addressChanged(FakeAddress.fid(2))
        runCurrent()
        val sent = relay.calls.drop(before)
        assertEquals(listOf("DELETE", "POST"), sent.map { it.method })
        assertEquals(JsonObject(mapOf("to" to PushRegistration.to(FakeAddress.fid(1)), "secret" to secret)), sent[0].body)
        assertEquals(JsonObject(mapOf("to" to PushRegistration.to(FakeAddress.fid(2)))), sent[1].body)
        assertNull("the old address's grant still handed out", push.registered(chores)["to"])
    }

    /**
     * Android only: with auto-init off, Firebase never refreshes its registration by itself, so
     * while an address is held it registers again once after each return to the front. A new
     * address Google gave meanwhile replaces the old, which is unbound as the new one is claimed.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testEachReturnToTheFrontRefreshesFirebasesRegistration() = runTest {
        val relay = FakeRelay()
        val address = FakeAddress()
        val push = granting(relay, address = address)
        var addresses = 0
        push.onAddress = { addresses++ }
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        val secret = relay.puts.single()["newSecret"]!!
        push.registerAll()
        runCurrent()
        assertEquals("not at each look", 0, address.refreshed)
        addresses = 0

        // Google dropped the registration, which Firebase's refresh finds.
        address.held = FakeAddress.fid(2)
        relay.challenge = {}
        push.cameToFront()
        runCurrent()
        val before = relay.calls.size
        push.registerAll()
        runCurrent()
        push.registerAll()
        runCurrent()
        assertEquals("once after the return", 1, address.refreshed)
        assertEquals(FakeAddress.fid(2), push.fcmAddress)
        assertEquals("Pilot Light's test that waits for an address hears of it", 1, addresses)
        val sent = relay.calls.drop(before)
        assertEquals(listOf("DELETE", "POST"), sent.map { it.method })
        assertEquals(JsonObject(mapOf("to" to PushRegistration.to(FakeAddress.fid(1)), "secret" to secret)), sent[0].body)
        assertEquals(JsonObject(mapOf("to" to PushRegistration.to(FakeAddress.fid(2)))), sent[1].body)
        assertEquals("started once", 1, address.started)
    }

    /** The test after a purchase is sealed to the self key, whose grant the relay must hold before /v1/test sends it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testTheSelfKeysGrantIsPutBeforeTheTest() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        val choresKey = keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        val key = keys.key(PushKeys.SELF_HOST, owner = false, create = true)!!
        relay.answer = { if (it.method == "PUT") FetchResponse(503) else relay.honest(it) }
        assertNull("the relay didn't take the grant", push.confirmed(key))
        relay.answer = relay::honest
        assertEquals(FakeAddress.fid(1) to PushRegistration.grant(key), push.confirmed(key))
        assertEquals(relay.grants(choresKey, key), relay.puts.last()["grants"])
    }

    /** Android only: a claim the relay never took stays owed, past a restart too, and goes again at the next update of the grants. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAClaimThatDidntReachTheRelayIsOwedAcrossLaunches() = runTest {
        val relay = FakeRelay()
        val preferences = MemoryStore()
        keys.key(chores.host, owner = true, create = true)!!
        relay.answer = { null }
        granting(relay, preferences).replied(chores.host, push = true, notifies = true)
        runCurrent()
        assertEquals(listOf("POST /v1/phone/claim"), relay.requests())

        relay.answer = relay::honest
        val later = granting(relay, preferences)
        later.updateGrants()
        runCurrent()
        assertEquals(listOf("POST /v1/phone/claim", "POST /v1/phone/claim", "PUT /v1/phone"), relay.requests())
        later.updateGrants()
        runCurrent()
        assertEquals("owed no more", 3, relay.calls.size)
    }

    /**
     * Android only: while Keystore refuses, as it may for a moment, the binding and the keys
     * count as unread, never as none. A challenge then isn't answered with an empty set under a
     * new secret, no PUT shrinks the set, and nothing goes until they open.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARecordThatWontOpenSendsNothing() = runTest {
        val seal = FlakySeal()
        val keys = PushKeys(File(temp.root, "flaky.json"), seal, sealing)
        val relay = FakeRelay()
        val push = granting(relay, keys = keys)
        val choresKey = keys.key(chores.host, owner = true, create = true)!!
        val guideKey = keys.key(guide.host, owner = false, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        val secret = relay.puts.single()["newSecret"]
        val before = relay.calls.size

        seal.failure = GeneralSecurityException("refused")
        push.answerClaim("c9")
        push.replied(guide.host, push = true, notifies = true)
        runCurrent()
        // The keys refuse while the binding opens.
        seal.failing = { it != "relay binding" }
        push.updateGrants()
        runCurrent()
        assertEquals("nothing went", before, relay.calls.size)

        seal.failure = null
        push.updateGrants()
        runCurrent()
        assertEquals(relay.grants(choresKey, guideKey), relay.puts.last()["grants"])
        assertEquals("under the secret it had", secret, relay.puts.last()["secret"])

        // The binding alone refuses: it's not taken for none, so nothing claims or answers.
        val bound = relay.calls.size
        seal.failure = GeneralSecurityException("refused")
        seal.failing = { it == "relay binding" }
        push.cameToFront()
        push.answerClaim("c9")
        runCurrent()
        assertEquals("nothing went while the binding refused", bound, relay.calls.size)
        seal.failure = null
        assertEquals("it opens with the secret it had", secret, JsonPrimitive(keys.binding().getOrThrow()!!.secret))
    }

    /**
     * Android only: a key broken for good, as one Keystore refuses for good on Android 12 and
     * below or one sealed under a Keystore key since replaced, opens nothing sent to it here. It's
     * left out of the set, so it can't hold back every app's grant.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testABrokenKeyIsLeftOutOfTheSet() = runTest {
        val seal = FlakySeal()
        val keys = PushKeys(File(temp.root, "flaky.json"), seal, sealing)
        val relay = FakeRelay()
        val push = granting(relay, keys = keys)
        val choresKey = keys.key(chores.host, owner = true, create = true)!!
        keys.key(guide.host, owner = false, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        push.replied(guide.host, push = true, notifies = true)
        runCurrent()

        seal.failure = AEADBadTagException("sealed under another key")
        seal.failing = { it == Discovery.normalizedHost(guide.host) }
        push.updateGrants()
        runCurrent()
        assertEquals(relay.grants(choresKey), relay.puts.last()["grants"])
    }

    /**
     * A keys file that can't be read is no word of which keys are left: the address isn't
     * retired as though none were, and nothing goes to the relay until the file reads.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAKeychainReadThatFailsSendsNothing() = runTest {
        val file = File(temp.root, "unread.json")
        val keys = PushKeys(file, KeySeal.random(), sealing)
        val relay = FakeRelay()
        val push = granting(relay, keys = keys)
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        val secret = keys.binding().getOrThrow()!!.secret
        val before = relay.calls.size

        // A folder in the file's place reads as an IOException.
        assertTrue(file.delete() && file.mkdir())
        push.cameToFront()
        push.updateGrants()
        runCurrent()
        assertEquals("nothing went", before, relay.calls.size)
        assertEquals(secret, keys.binding().getOrThrow()!!.secret)
    }

    /**
     * A challenge whose answer didn't get through is answered again at the next return to the
     * front while it's fresh, as the relay pushes one challenge each window: one older than 20
     * minutes is claimed afresh.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAChallengeThatDidntGetThroughIsAnsweredAgain() = runTest {
        var clock = Instant.parse("2026-11-03T12:00:00Z")
        val relay = FakeRelay()
        val push = granting(relay, now = { clock })
        keys.key(chores.host, owner = true, create = true)!!
        relay.answer = { if (it.method == "PUT") FetchResponse(429) else relay.honest(it) }
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        assertEquals(listOf("POST /v1/phone/claim", "PUT /v1/phone"), relay.requests())

        clock = clock.plusSeconds(19 * 60)
        push.cameToFront()
        runCurrent()
        assertEquals("answered again, with no claim", listOf("POST /v1/phone/claim", "PUT /v1/phone", "PUT /v1/phone"), relay.requests())
        assertEquals(JsonPrimitive("c1"), relay.puts.last()["c"])

        clock = clock.plusSeconds(2 * 60)
        relay.answer = relay::honest
        push.cameToFront()
        runCurrent()
        assertEquals(listOf("POST /v1/phone/claim", "PUT /v1/phone"), relay.requests().drop(3))
        assertEquals(JsonPrimitive("c2"), relay.puts.last()["c"])
        assertNotNull(push.registered(chores)["to"])
    }

    /** The relay takes 64 grants at most: the self key's stays in a set that's full, so Pilot Light's test can go. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testTheSelfKeysGrantStaysInAFullSet() = runTest {
        val relay = FakeRelay()
        val preferences = MemoryStore()
        val hosts = (0..64).map { "app$it.example.ts.net" }
        preferences.putString(PushRegistration.NOTIFIES_KEY, Json.encodeToString(hosts))
        val push = granting(relay, preferences)
        val apps = hosts.map { keys.key(it, owner = false, create = true)!! }
        // One wants the address, so there is one.
        push.replied(hosts[0], push = true, notifies = true)
        runCurrent()
        val hashes = apps.map { PushRegistration.grantHash(it, relay.secret) }
        // One whose hash sorts after every app's, so a cut by hash alone would drop it.
        var own: ByteArray
        do {
            keys.delete(PushKeys.SELF_HOST)
            own = keys.key(PushKeys.SELF_HOST, owner = false, create = true)!!
        } while (hashes.any { it > PushRegistration.grantHash(own, relay.secret) })
        push.updateGrants()
        runCurrent()
        val put = relay.puts.last()["grants"]!!.jsonArray
        assertEquals(64, put.size)
        assertTrue(JsonPrimitive(PushRegistration.grantHash(own, relay.secret)) in put)
    }

    /** A re-invite's new key under a host already in the set: the set with its new grant is put, and the registration waits for it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testANewKeyUnderAKnownHostIsPut() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        keys.key(guide.host, owner = false, create = true)!!
        push.replied(guide.host, push = true, notifies = true)
        runCurrent()
        assertNotNull(push.registered(guide)["to"])

        keys.delete(guide.host)
        val again = keys.key(guide.host, owner = false, create = true)!!
        assertNull("withheld until the relay holds the new grant", push.registered(guide)["to"])
        runCurrent()
        assertEquals(relay.grants(again), relay.puts.last()["grants"])
        assertEquals(JsonPrimitive(PushRegistration.grant(again)), push.registered(guide)["grant"])
    }

    /** A bound phone puts its set again, unchanged, at a return to the front once the relay last confirmed it over 300 days ago, as the relay keeps a row 400. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAPutOlderThan300DaysGoesAgain() = runTest {
        var clock = Instant.parse("2026-11-03T12:00:00Z")
        val relay = FakeRelay()
        val push = granting(relay, now = { clock })
        val key = keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        val secret = relay.puts.single()["newSecret"]

        clock = clock.plusSeconds(299L * 86_400)
        push.cameToFront()
        runCurrent()
        assertEquals(1, relay.puts.size)
        clock = clock.plusSeconds(2L * 86_400)
        push.cameToFront()
        runCurrent()
        assertEquals(2, relay.puts.size)
        assertEquals(relay.grants(key), relay.puts.last()["grants"])
        assertEquals(secret, relay.puts.last()["secret"])
        push.cameToFront()
        runCurrent()
        assertEquals("confirmed again", 2, relay.puts.size)
    }

    /** A phone with no Pilot Light computer never tells the relay its address: it claims once its set holds an app's grant, or a purchase makes the self key. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAPhoneWithNoPilotLightComputerNeverClaims() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        // A connector that wants the address, with no key for it here yet.
        push.replied(chores.host, push = true)
        runCurrent()
        assertEquals(FakeAddress.fid(1), push.fcmAddress)
        push.cameToFront()
        push.updateGrants()
        runCurrent()
        assertEquals(emptyList<String>(), relay.requests())

        val own = keys.key(PushKeys.SELF_HOST, owner = false, create = true)!!
        push.updateGrants()
        runCurrent()
        assertEquals(listOf("POST /v1/phone/claim", "PUT /v1/phone"), relay.requests())
        assertEquals(relay.grants(own), relay.puts.single()["grants"])
    }

    /** A retired address and its secret are kept until a DELETE gets through, tried again at each return to the front. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARetiredAddressIsDeletedOnceItGetsThrough() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        val secret = relay.puts.single()["newSecret"]!!
        val unbind = JsonObject(mapOf("to" to PushRegistration.to(FakeAddress.fid(1)), "secret" to secret))

        relay.answer = { if (it.method == "DELETE") null else relay.honest(it) }
        push.addressChanged(FakeAddress.fid(2))
        runCurrent()
        push.updateGrants()
        runCurrent()
        assertEquals("tried once", 1, relay.calls.count { it.method == "DELETE" })

        // Only the relay's 204 is through: a 429, a 200 from a sign-in page, or a 400 or 403 from an edge in front of the relay goes again at the next return.
        for (status in listOf(429, 200, 400, 403)) {
            relay.answer = { if (it.method == "DELETE") FetchResponse(status) else relay.honest(it) }
            push.cameToFront()
            runCurrent()
        }
        relay.answer = relay::honest
        push.cameToFront()
        runCurrent()
        assertEquals(List(6) { unbind }, relay.calls.filter { it.method == "DELETE" }.map { it.body })
        push.cameToFront()
        runCurrent()
        assertEquals("gone once it got through", 6, relay.calls.count { it.method == "DELETE" })
    }

    /**
     * A set the relay refused, as with a 429, isn't put again at each look for a registration,
     * only at the next change to the set or return to the front.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARefusedPutWaitsForTheFront() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        relay.answer = { if (it.method == "PUT") FetchResponse(429) else relay.honest(it) }
        keys.key(guide.host, owner = false, create = true)!!
        push.replied(guide.host, push = true, notifies = true)
        runCurrent()
        assertEquals(2, relay.puts.size)
        repeat(3) { assertNull(push.registered(guide)["to"]) }
        runCurrent()
        assertEquals("not again at each look", 2, relay.puts.size)

        relay.answer = relay::honest
        push.cameToFront()
        runCurrent()
        assertEquals("again at the front", 3, relay.puts.size)
        assertNotNull(push.registered(guide)["to"])
    }

    /** A 409 with no seq, or one the relay wouldn't take, is refused as a 429 is: one PUT, and none again for the same set at a look. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAConflictWithNoSeqIsntPutAgainAtALook() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        relay.answer = { if (it.method == "PUT") FetchResponse(409) else relay.honest(it) }
        keys.key(guide.host, owner = false, create = true)!!
        push.replied(guide.host, push = true, notifies = true)
        runCurrent()
        assertEquals("one PUT", 2, relay.puts.size)
        repeat(3) { assertNull(push.registered(guide)["to"]) }
        runCurrent()
        assertEquals("none again at a look", 2, relay.puts.size)
    }

    /**
     * A binding that won't open just now leaves the registration unsent, rather than sent without
     * the address, which would take it from the connector until the next one.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAnUnreadableBindingSendsNoRegistration() = runTest {
        val seal = FlakySeal()
        val keys = PushKeys(File(temp.root, "flaky.json"), seal, sealing)
        val relay = FakeRelay()
        val push = granting(relay, keys = keys)
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()

        seal.failure = GeneralSecurityException("refused")
        seal.failing = { it == "relay binding" }
        assertNull(push.due(chores))
        seal.failure = null
        assertEquals(PushRegistration.to(FakeAddress.fid(1)), push.registered(chores)["to"])
    }

    /** The test after a purchase goes once the claim binds, with no return to the front: the claim's answer brings it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testTheTestGoesOnceTheClaimBinds() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        // A connector that wants the address, with no key for it here, so there's one and nothing to claim.
        push.replied(chores.host, push = true)
        runCurrent()
        var challenge: String? = null
        relay.challenge = { challenge = it }
        val posted = CompletableDeferred<String>()
        val tests = MemoryStore()
        suspend fun send() = PilotLightTest.sendIfDue("play:t1", on = true, push.fcmAddress, keys, sealing, tests, shows = { true }, confirmed = push::confirmed) { posted.complete(it) }
        push.onAddress = { backgroundScope.launch { send() } }
        assertFalse("unbound, it claims", send())
        assertEquals(listOf("POST /v1/phone/claim"), relay.requests())

        push.answerClaim(challenge!!)
        val body = json(posted.await())
        assertEquals(PushRegistration.to(FakeAddress.fid(1)), body["to"])
        assertEquals(JsonPrimitive(PushRegistration.grant(keys.key(PushKeys.SELF_HOST, owner = false, create = false)!!)), body["grant"])
    }

    /** A bound phone whose set is left with no grant deletes its row, so a phone with no Pilot Light computer holds none, and keeps the address and its secret until the DELETE gets through. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAPhoneWithNoGrantsLeftDeletesItsRow() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        // A connector that wants the address, with no key for it here, and a purchase's self key.
        push.replied(chores.host, push = true)
        keys.key(PushKeys.SELF_HOST, owner = false, create = true)!!
        push.updateGrants()
        runCurrent()
        assertEquals(listOf("POST /v1/phone/claim", "PUT /v1/phone"), relay.requests())
        val unbind = JsonObject(mapOf("to" to PushRegistration.to(FakeAddress.fid(1)), "secret" to JsonPrimitive(relay.secret)))

        relay.answer = { if (it.method == "DELETE") FetchResponse(503) else relay.honest(it) }
        keys.delete(PushKeys.SELF_HOST)
        push.updateGrants()
        runCurrent()
        push.updateGrants()
        runCurrent()
        assertEquals("no PUT of an empty set", listOf("DELETE /v1/phone"), relay.requests().drop(2))
        assertEquals(unbind, relay.calls.last().body)
        assertNull("unbound", keys.binding().getOrThrow()!!.secret)

        relay.answer = relay::honest
        push.cameToFront()
        runCurrent()
        push.cameToFront()
        runCurrent()
        assertEquals("deleted again until it got through, and never claimed", listOf("DELETE /v1/phone", "DELETE /v1/phone"), relay.requests().drop(2))
        assertEquals(emptyList<PushKeys.Retired>(), keys.binding().getOrThrow()!!.retired)

        // A grant that comes back in the same front, as with a purchase after the row went, is claimed at once.
        keys.key(PushKeys.SELF_HOST, owner = false, create = true)!!
        push.updateGrants()
        runCurrent()
        keys.delete(PushKeys.SELF_HOST)
        push.updateGrants()
        runCurrent()
        val own = keys.key(PushKeys.SELF_HOST, owner = false, create = true)!!
        push.updateGrants()
        runCurrent()
        assertEquals(listOf("POST /v1/phone/claim", "PUT /v1/phone", "DELETE /v1/phone", "POST /v1/phone/claim", "PUT /v1/phone"), relay.requests().drop(4))
        assertEquals(relay.grants(own), relay.puts.last()["grants"])
    }

    /** A claim of an app already here renews its key in place: the set with the new grant is put, with no DELETE and no claim, though it was the only grant. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARenewedKeyIsPutWithoutClaimingAgain() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        val old = keys.key(guide.host, owner = false, create = true)!!
        push.replied(guide.host, push = true, notifies = true)
        runCurrent()
        val before = relay.calls.size

        push.renew(guide) { it() }
        runCurrent()
        val renewed = keys.key(guide.host, owner = false, create = false)!!
        assertFalse(renewed.contentEquals(old))
        assertEquals(listOf("PUT /v1/phone"), relay.requests().drop(before))
        assertEquals(relay.grants(renewed), relay.puts.last()["grants"])
        assertEquals(JsonPrimitive(PushRegistration.grant(renewed)), push.registered(guide)["grant"])
    }

    /** A binding gone from its store, its file missing or its seal broken, is none: the phone claims afresh. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testABindingLostFromItsStoreClaimsAgain() = runTest {
        val relay = FakeRelay()
        val push = granting(relay)
        val key = keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        val file = File(temp.root, "push-binding.json")

        for (lose in listOf({ assertTrue(file.delete()) }, { file.writeBytes(ByteArray(64)) })) {
            lose()
            val before = relay.calls.size
            push.cameToFront()
            runCurrent()
            assertEquals(listOf("POST /v1/phone/claim", "PUT /v1/phone"), relay.requests().drop(before))
            assertEquals(relay.grants(key), relay.puts.last()["grants"])
            assertNotNull(keys.binding().getOrThrow()!!.secret)
        }
    }

    /**
     * A launch that knows which computers want the address, with no key or binding, as when
     * their files are gone: the first look makes the key and claims the address, with no return
     * to the front, and a later look waits for the claim's challenge.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARestoredPhoneClaimsAtItsFirstLook() = runTest {
        val relay = FakeRelay()
        val preferences = MemoryStore()
        preferences.putString(PushRegistration.ADDRESS_KEY, FakeAddress.fid(1))
        preferences.putString(PushRegistration.WANTED_KEY, """["${chores.host}"]""")
        preferences.putString(PushRegistration.NOTIFIES_KEY, """["${chores.host}"]""")
        val push = granting(relay, preferences)
        relay.challenge = {}
        runCurrent()
        assertEquals("a claim with no grant to hold", emptyList<String>(), relay.requests())
        assertNotNull(push.due(chores))
        runCurrent()
        assertEquals(listOf("POST /v1/phone/claim"), relay.requests())
        assertNotNull("the claim's challenge hasn't come", push.due(chores))
        runCurrent()
        assertEquals("a claim at every look", 1, relay.calls.size)
    }

    /**
     * A registration that got no answer, through a node whose last look its computer answered,
     * brings the node's next look a minute on, and the look's answer sends it again: just after a
     * join or a sign-in the computer's node may not know this phone's yet, with no look due.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARegistrationLeftUnansweredBringsTheNextLook() = runTest {
        val rig = lookRig(COACH) { null }
        until("the registration went") { rig.posts(COACH) == 1 }
        val looks = rig.looks(COACH)
        advanceTimeBy(75_000)
        until("the next look sent it again") { rig.posts(COACH) == 2 }
        assertEquals(looks + 1, rig.looks(COACH))
    }

    /** A registration its connector took brings no look, and the next one, left unanswered, does. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAnAnsweredRegistrationBringsNoLook() = runTest {
        var answer: FetchResponse? = FetchResponse(200, "{}".toByteArray())
        val rig = lookRig(COACH) { answer }
        until("the registration went") { rig.posts(COACH) == 1 }
        val looks = rig.looks(COACH)
        advanceTimeBy(75_000)
        assertEquals("a look for a registration taken", looks, rig.looks(COACH))
        answer = null
        rig.push.cameToFront()
        rig.push.registerAll()
        until("the registration went again") { rig.posts(COACH) == 2 }
        advanceTimeBy(11_000)
        until("a look for one unanswered") { rig.looks(COACH) == looks + 1 }
    }

    /**
     * A registration refused with the connector's own failure (5xx), or with its not knowing this
     * phone's node yet (`unknown_caller`), brings the next look. One refused for good, as by a
     * connector without Pilot Light, for a bad request or for a caller not invited (a 403 with
     * `not_invited`), brings none.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testOnlyARefusalWorthAnotherTryBringsTheNextLook() = runTest {
        val unknown = """{"error":"unknown caller","code":"unknown_caller"}"""
        val notInvited = """{"error":"not invited","code":"not_invited"}"""
        val notFound = """{"error":"404 page not found","code":"not_found"}"""
        for ((status, body, looks) in listOf(Triple(503, "", true), Triple(403, unknown, true), Triple(403, notInvited, false), Triple(404, notFound, false), Triple(400, "", false))) {
            val rig = lookRig(COACH) { FetchResponse(status, body.toByteArray(), mapOf("Content-Type" to "application/json")) }
            until("the registration went") { rig.posts(COACH) == 1 }
            val before = rig.looks(COACH)
            advanceTimeBy(75_000)
            runCurrent()
            assertEquals("answered $status", looks, rig.looks(COACH) > before)
        }
    }

    /**
     * A removal owed to a computer the node's last look didn't reach (asleep, say, for days) brings
     * no look, or Ovenlight would look every minute until the removal is given up on. One owed to a
     * computer that answered does.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARemovalOwedToAComputerThatMissedTheLastLookBringsNoLook() = runTest {
        // Coach's computer is listed offline, so no look asks it.
        var notes: FetchResponse? = FetchResponse(200, "{}".toByteArray())
        val rig = lookRig(COACH, NOTES, online = setOf(NOTES)) { if (it == NOTES) notes else null }
        until("registered at Notes") { rig.posts(NOTES) == 1 }
        val looks = rig.looks(NOTES)
        val (coachApp, notesApp) = rig.apps
        rig.push.forget(coachApp, listOf(notesApp)).joinAll()
        assertEquals("the removal didn't go", 1, rig.posts(COACH))
        advanceTimeBy(75_000)
        runCurrent()
        assertEquals("a look for a removal owed to a computer that missed the last", looks, rig.looks(NOTES))
        notes = null
        rig.push.forget(notesApp, emptyList()).joinAll()
        advanceTimeBy(11_000)
        until("a look for one owed to a computer that answered") { rig.looks(NOTES) == looks + 1 }
    }

    /**
     * What was sent stands for the node it went through: this phone's node back under a new
     * StableID while Ovenlight stays open (a sign-in in the in-app browser, say) registers again at
     * that read, with no look or return to the front. The same ID under a new node key, as after a
     * key expiry's re-auth, keeps what the connector holds, and so does a first read.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testANodeBackUnderANewStableIDRegistersAgain() = runTest {
        val rig = lookRig(COACH) { FetchResponse(200, "{}".toByteArray()) }
        rig.nodes.onStatus = { node, status -> rig.push.followNodes(status, rig.apps.filter { rig.nodes.node(it) === node }) { _, rekey -> rekey() } }
        until("the registration went") { rig.posts(COACH) == 1 }
        val looks = rig.looks(COACH)
        for ((id, key, what) in listOf(Triple("s1", "k1", "a first read"), Triple("s1", "k2", "a new node key"))) {
            rig.read(id, key)
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals("$what sent it again", 1, rig.posts(COACH))
        }
        rig.read("s2", "k2")
        advanceTimeBy(10_000)
        until("a new StableID sent nothing") { rig.posts(COACH) == 2 }
        assertEquals("a look came", looks, rig.looks(COACH))
    }

    /**
     * A registration on its way as the node comes back under a new StableID stands for the node
     * it went through: its answer, a 200 that comes after the read, doesn't count it as sent
     * through the new one, which registers again once it's in, with no return to the front.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARegistrationOnItsWayUnderAnOldStableIDGoesAgain() = runTest {
        val rig = lookRig(COACH) { FetchResponse(200, "{}".toByteArray()) }
        rig.nodes.onStatus = { node, status -> rig.push.followNodes(status, rig.apps.filter { rig.nodes.node(it) === node }) { _, rekey -> rekey() } }
        until("the registration went") { rig.posts(COACH) == 1 }
        rig.read("s1", "k1")
        advanceTimeBy(10_000)
        runCurrent()
        // The registration through the node's next StableID waits for its answer.
        val respond = rig.clients.respond!!
        val onItsWay = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        rig.clients.answering = { request ->
            if (request.url.encodedPath == "/__ovenlight/push" && !onItsWay.isCompleted) {
                onItsWay.complete(Unit)
                answer.await()
            }
            respond(request)
        }
        rig.read("s2", "k1")
        advanceTimeBy(10_000)
        until("a new StableID sent nothing") { onItsWay.isCompleted }
        rig.read("s3", "k1")
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals("sent again before the answer", 2, rig.posts(COACH))
        answer.complete(Unit)
        until("the answer to one sent through the old StableID stood for the new one") { rig.posts(COACH) == 3 }
    }

    /**
     * One on its way when its app is forgotten after the read that put it out of date sends
     * nothing more: the removal owed outranks it.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAnOutOfDateRegistrationOnItsWayGoesNoMoreForAForgottenApp() = runTest {
        val rig = lookRig(COACH) { FetchResponse(200, "{}".toByteArray()) }
        rig.nodes.onStatus = { node, status -> rig.push.followNodes(status, rig.apps.filter { rig.nodes.node(it) === node }) { _, rekey -> rekey() } }
        until("the registration went") { rig.posts(COACH) == 1 }
        rig.read("s1", "k1")
        advanceTimeBy(10_000)
        runCurrent()
        val respond = rig.clients.respond!!
        val onItsWay = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        rig.clients.answering = { request ->
            if (request.url.encodedPath == "/__ovenlight/push" && !onItsWay.isCompleted) {
                onItsWay.complete(Unit)
                answer.await()
            }
            respond(request)
        }
        rig.read("s2", "k1")
        advanceTimeBy(10_000)
        until("a new StableID sent nothing") { onItsWay.isCompleted }
        rig.read("s3", "k1")
        advanceTimeBy(10_000)
        runCurrent()
        rig.push.forget(rig.apps.single(), emptyList(), send = false)
        answer.complete(Unit)
        runCurrent()
        assertEquals("a forgotten app registered again", 2, rig.posts(COACH))
    }

    /**
     * Android only, as the iPhone never marks a removal: a removal on its way as what its host's
     * registration says changes leaves no mark, so a later registration at its slot goes once.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARemovalOnItsWayLeavesNoMark() = runTest {
        val rig = lookRig(COACH) { FetchResponse(200, "{}".toByteArray()) }
        val coach = rig.apps.single()
        until("the registration went") { rig.posts(COACH) == 1 }
        val respond = rig.clients.respond!!
        val onItsWay = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        rig.clients.answering = { request ->
            if (request.url.encodedPath == "/__ovenlight/push" && !onItsWay.isCompleted) {
                onItsWay.complete(Unit)
                answer.await()
            }
            respond(request)
        }
        val removal = rig.push.forget(coach, emptyList())
        until("the removal is on its way") { onItsWay.isCompleted }
        rig.push.setOn(false, coach)
        runCurrent()
        answer.complete(Unit)
        removal.joinAll()
        assertEquals(2, rig.posts(COACH))
        rig.push.registerIfDue(coach, rig.nodes.owner)
        until("the registration went") { rig.posts(COACH) >= 3 }
        runCurrent()
        assertEquals("a registration at a removal's slot went twice", 3, rig.posts(COACH))
    }

    /**
     * Android only, as the iPhone reads what's due before its send starts: a registration that
     * went out of date while it read what's due, and found nothing it could send (a key Keystore
     * wouldn't seal), leaves no mark, so the next one's answer sends nothing more.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARegistrationThatFoundNothingDueLeavesNoMark() = runTest {
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        val seal = FlakySeal()
        val keys = PushKeys(File(temp.root, "flaky.json"), seal, sealing)
        val push = PushRegistration(
            keys, MemoryStore(), nodes, backgroundScope, notices, FakeAddress(), { emptyList() }, io = StandardTestDispatcher(testScheduler),
        )
        val app = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        var posts = 0
        val send: Send = {
            posts++
            FetchResponse(200, "{}".toByteArray())
        }
        seal.sealFailure = GeneralSecurityException("refused")
        push.registerIfDue(app) { send }
        // Out of date before it reads what's due.
        push.registerAgain()
        runCurrent()
        assertEquals("sent with no key", 0, posts)
        seal.sealFailure = null
        push.registerIfDue(app) { send }
        runCurrent()
        assertEquals("sent again after an answer to one that went as it is", 1, posts)
    }

    private class LookRig(val clients: FakeClients, val nodes: NodeManager, val push: PushRegistration, val apps: List<WebApp>, val peers: String) {
        /** The looks that asked [host]: each asks for its manifest. */
        fun looks(host: String) = clients.requests.count { it.url.host == host && it.url.encodedPath == OvenlightManifest.path }

        /** The registrations and removals posted to [host]. */
        fun posts(host: String) = clients.requests.count { it.url.host == host && it.url.encodedPath == "/__ovenlight/push" }

        /** The node's next status read lists this phone under StableID [id] and node key [key]. */
        fun read(id: String, key: String) {
            clients.status[Membership.ownerID] = status("Running", peers = peers, self = self(""""ID":"$id","PublicKey":"nodekey:$key","""))
        }
    }

    /**
     * The owner's node up through its poll, with an app found at each of [hosts], each with a key
     * and those [online] listed online, their computers answering each look and [answer] answering
     * each registration and removal at a host (null: nothing answers), and each look's answers
     * registering, as the app model wires them.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.lookRig(vararg hosts: String, online: Set<String> = hosts.toSet(), answer: (host: String) -> FetchResponse?): LookRig {
        val clients = FakeClients()
        val dir = File(temp.root, UUID.randomUUID().toString())
        val nodes = NodeManager(
            clients, MemoryStore(), MembershipStore(File(dir, "Ovenlight").apply { mkdirs() }), File(dir, "tailscale"),
            backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, {},
        )
        val apps = hosts.map { WebApp(it.substringBefore('.'), URI("https://$it/"), discovered = true) }
        val push = PushRegistration(keys, MemoryStore(), nodes, backgroundScope, notices, FakeAddress(), { apps }, io = StandardTestDispatcher(testScheduler))
        apps.forEach { keys.key(it.host, owner = true, create = true)!! }
        nodes.onAnswered = { push.registerAll() }
        clients.respond = { request ->
            when (request.url.encodedPath) {
                OvenlightManifest.path -> FetchResponse(200, """{"name":"${request.url.host}","version":1}""".toByteArray())
                "/__ovenlight/push" -> answer(request.url.host)
                else -> null
            }
        }
        val peers = hosts.mapIndexed { i, host ->
            val name = host.substringBefore('.')
            """"$name":{"ID":"n$i","HostName":"$name","DNSName":"$host.","OS":"linux","Online":${host in online},"Tags":["tag:ovenlight-app-$name"]}"""
        }.joinToString(",")
        clients.status[Membership.ownerID] = status("Running", peers = peers, self = self())
        nodes.enableOwner()
        advanceTimeBy(100)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        return LookRig(clients, nodes, push, apps, peers)
    }
}

/** Lets the test dispatcher and the threads it hands work to (the keys' file) run until [done], for up to five seconds. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.until(what: String, done: () -> Boolean) {
    repeat(1000) {
        runCurrent()
        if (done()) return
        Thread.sleep(5)
    }
    fail("never $what")
}

/** A seal whose open fails with [failure] for the names [failing] picks, and whose seal runs [sealing], then fails with [sealFailure], while each is set. */
internal class FlakySeal : KeySeal(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()) {
    var failure: Exception? = null
    var failing: (name: String) -> Boolean = { true }
    var sealing: () -> Unit = {}
    var sealFailure: GeneralSecurityException? = null

    override fun open(sealed: ByteArray, name: String): ByteArray {
        if (failing(name)) failure?.let { throw it }
        return super.open(sealed, name)
    }

    override fun seal(plain: ByteArray, name: String): ByteArray {
        sealing()
        sealFailure?.let { throw it }
        return super.seal(plain, name)
    }
}

/** A refusal as Keystore gives one it says may pass, from Android 13: a busy backend's. */
fun passingRefusal(): InvalidKeyException {
    val busy = android.security.KeyStoreException::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType, String::class.java)
        .apply { isAccessible = true }.newInstance(-28, "Keystore operation failed")
    assertTrue("a KeyMint code Keystore calls transient", busy.isTransientFailure)
    return InvalidKeyException("Keystore operation failed", busy)
}

/** Android only: the push keys' Keystore key, through a stand-in for Keystore. */
@RunWith(AndroidJUnit4::class)
class PushKeySealTests {
    /**
     * From Android 13, Keystore says whether a refusal may pass: a key it refuses that way waits
     * for the next try, and one it refuses without saying so is replaced.
     */
    @Test
    fun testAKeyKeystoreSaysMayPassWaits() {
        val file = File.createTempFile("push-keys", ".json").also { it.delete() }
        try {
            val seal = FlakySeal()
            val keys = PushKeys(file, seal, FakeSealing())
            val host = "chores.example.ts.net"
            val key = keys.key(host, owner = true, create = true)!!
            val onDisk = file.readText()
            seal.failure = passingRefusal()
            assertNull("it waits", keys.key(host, owner = true, create = true))
            assertEquals("and the saved key is kept", onDisk, file.readText())
            seal.failure = InvalidKeyException("Keystore operation failed")
            val replaced = keys.key(host, owner = true, create = true)
            assertNotNull("one with no word that it may pass is replaced", replaced)
            assertFalse(key.contentEquals(replaced))
        } finally {
            file.delete()
        }
    }

    /** A seal Keystore refuses twice, saying the refusal may pass, makes no key and keeps the one every other push key is sealed under. */
    @Test
    fun testASealKeystoreSaysMayPassKeepsTheKey() {
        val file = File.createTempFile("push-keys", ".json").also { it.delete() }
        try {
            val seal = FlakySeal()
            val keys = PushKeys(file, seal, FakeSealing())
            val chores = keys.key("chores.example.ts.net", owner = true, create = true)!!
            seal.sealFailure = passingRefusal()
            assertNull("no key for now", keys.key("guide.other.ts.net", owner = false, create = true))
            seal.sealFailure = null
            assertArrayEquals("the saved key still opens", chores, keys.key("chores.example.ts.net", owner = true, create = false))
        } finally {
            file.delete()
        }
    }

    /**
     * Below 13, where Keystore can't say a refusal may pass, a seal refused in one launch keeps
     * the key every other push key is sealed under, and one refused in a later launch too gives
     * way to a new one (opens: testAKeyThatFailsToOpenOnceIsNotReplaced).
     */
    @Test
    @Config(sdk = [30])
    fun testOneLaunchsRefusalsBelowAndroid13KeepTheKeys() {
        val file = File.createTempFile("push-keys", ".json").also { it.delete() }
        try {
            val seal = FlakySeal()
            val first = PushKeys(file, seal, FakeSealing(), launch = "first")
            val chores = first.key("chores.example.ts.net", owner = true, create = true)!!
            seal.sealFailure = InvalidKeyException("Keystore operation failed")
            assertNull("no key for now", first.key("guide.other.ts.net", owner = false, create = true))
            seal.sealFailure = null
            assertArrayEquals("the saved key still opens", chores, first.key("chores.example.ts.net", owner = true, create = false))
            seal.sealFailure = InvalidKeyException("Keystore operation failed")
            assertNull("refused again after it worked", first.key("guide.other.ts.net", owner = false, create = true))
            val later = PushKeys(file, seal, FakeSealing(), launch = "later")
            seal.sealFailure = InvalidKeyException("Keystore operation failed")
            assertNull(later.key("guide.other.ts.net", owner = false, create = true))
            seal.sealFailure = null
            assertNotNull(later.key("guide.other.ts.net", owner = false, create = true))
            assertNull("the keys sealed under the old one open no more", later.key("chores.example.ts.net", owner = true, create = false))
        } finally {
            file.delete()
            File("${file.path}.refused").delete()
        }
    }

    /** It has no lock limit, so a locked phone opens a wake's revocation, and it's made once there is none, under the alias phones have. */
    @Test
    fun testThePushKeysKeyWorksWhileLocked() = StandInKeystore().use { keystore ->
        val file = File.createTempFile("push-keys", ".json").also { it.delete() }
        val keyguard = ApplicationProvider.getApplicationContext<Context>().getSystemService(KeyguardManager::class.java)
        shadowOf(keyguard).setIsDeviceLocked(true)
        fun seal() = KeystoreSeal(keyguard, "pilot-light-push-keys", unlockedOnly = false)
        try {
            val keys = PushKeys(file, seal(), FakeSealing())
            val key = keys.key("chores.example.ts.net", owner = true, create = true)!!
            val spec = keystore.specs.single()
            assertFalse("works while locked", spec.isUnlockedDeviceRequired)
            assertFalse(seal().isLocked)
            assertEquals("pilot-light-push-keys", spec.keystoreAlias)
            assertTrue(spec.blockModes.contentEquals(arrayOf("GCM")))
            assertArrayEquals(key, PushKeys(file, seal(), FakeSealing()).key("chores.example.ts.net", owner = true, create = false))
            assertNotNull(keys.key("guide.other.ts.net", owner = false, create = true))
            assertEquals("one Keystore key for every push key", 1, keystore.specs.size)
        } finally {
            file.delete()
        }
    }
}

/**
 * Android only: Firebase draws a notification message itself, from the plaintext it carries, so
 * none gets that far: Play services isn't Ovenlight's notification delegate, and the service
 * drops each one before Firebase's own code sees it. Data messages and addresses go on.
 */
@RunWith(AndroidJUnit4::class)
class FirebaseNotificationTests {
    @Test
    fun testFirebaseDrawsNoNotificationItself() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val metaData = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData
        assertFalse("Play services draws none", metaData.getBoolean("firebase_messaging_notification_delegation_enabled", true))
        fun message(vararg extras: Pair<String, String>) = Intent("com.google.android.c2dm.intent.RECEIVE").apply { for ((key, value) in extras) putExtra(key, value) }
        assertTrue(OvenlightMessagingService.drawnByFirebase(message("gcm.n.e" to "1", "gcm.n.title" to "Pay now")))
        assertTrue("under the older keys", OvenlightMessagingService.drawnByFirebase(message("gcm.notification.e" to "1")))
        assertFalse("an alert", OvenlightMessagingService.drawnByFirebase(message("s" to "sealed")))
        assertFalse("a wake", OvenlightMessagingService.drawnByFirebase(message("w" to "1")))
        assertFalse("an address", OvenlightMessagingService.drawnByFirebase(Intent("com.google.firebase.messaging.NEW_TOKEN").putExtra("token", "t")))
    }
}

/** Android only: each notification's tap carries its own message, even where two tags share a hash code. */
@RunWith(AndroidJUnit4::class)
class NotificationTapTests {
    @Test
    fun testEachNotificationsTapOpensItsOwnMessage() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notices = AndroidNotices(context)
        val tags = listOf("h Aa", "h BB")
        assertEquals("the same hash code", tags[0].hashCode(), tags[1].hashCode())
        for (tag in tags) notices.post("app", tag, PushPresentation("Bins", "Chores", "Tonight", "h", quiet = false), "sealed $tag", "node $tag")
        val shown = context.getSystemService(NotificationManager::class.java).activeNotifications.associate { it.tag to it.notification.contentIntent }
        assertNotEquals(shown.getValue(tags[0]), shown.getValue(tags[1]))
        for (tag in tags) assertEquals("sealed $tag", shadowOf(shown.getValue(tag)).savedIntent.getStringExtra(AndroidNotices.SEALED))
        for (tag in tags) assertEquals("and its node", "node $tag", AndroidNotices.node(shadowOf(shown.getValue(tag)).savedIntent))
    }

    /**
     * The free month's reminder shows alone on Pilot Light's channel, one at a time, and its tap
     * carries no message and no node: MainActivity reads it as the reminder's and opens
     * Pilot Light ([AppModel.openReminder]), never an app.
     */
    @Test
    fun testTheTrialRemindersTapOpensPilotLight() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = context.getSystemService(NotificationManager::class.java)
        val notices = AndroidNotices(context)
        notices.postReminder("Ends", "Renews")
        notices.postReminder("Pilot Light: free till Feb 15", "Then it renews")
        val shown = manager.activeNotifications.single()
        assertEquals(PilotLightReminder.ID, shown.tag)
        assertEquals(PushChannels.PILOT_LIGHT, shown.notification.channelId)
        assertEquals("Pilot Light: free till Feb 15", shown.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
        val tap = shadowOf(shown.notification.contentIntent).savedIntent
        assertEquals(AndroidNotices.OPEN_NOTIFICATION, tap.action)
        assertTrue(AndroidNotices.reminder(tap))
        assertNull(AndroidNotices.sealed(tap))
        assertNull(AndroidNotices.node(tap))
        assertFalse("an Offline Alert's tap isn't the reminder's", AndroidNotices.reminder(Intent(AndroidNotices.OPEN_NOTIFICATION).putExtra(AndroidNotices.SEALED, "sealed")))
    }

    /**
     * Android only: once Play shows the free month's purchase no longer renews, the reminder the
     * store showed goes from the shade, and nothing else does. The store is wired to the shade
     * as Ovenlight wires it.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAShownReminderIsTakenBack() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = context.getSystemService(NotificationManager::class.java)
        val notices = AndroidNotices(context)
        val preferences = MemoryStore()
        var wall = Instant.parse("2027-01-15T08:00:00Z")
        var owned = emptyList<PlayPurchase>()
        var billing: FakeBilling? = null
        val store = PilotLightStore(
            preferences, FakeComputers("a.ts.net" to PilotLightStatus()), makeBilling = { updated -> FakeBilling(preferences, { owned }, updated).also { billing = it } },
            scope = this, clock = { wall }, zone = { java.time.ZoneOffset.UTC },
            postReminder = notices::postReminder, takeBackReminder = notices::takeBackReminder,
        )
        store.opened(emptyList())
        store.buy(store.plans.value!!.first(), activity = null)
        val made = PlayPurchase("free", listOf(PilotLightStore.PRODUCT), PlayPurchase.State.Purchased, acknowledged = true, autoRenewing = true, time = wall.toEpochMilli())
        owned = listOf(made)
        billing!!.updated(PurchaseUpdate.Purchases(owned))
        runCurrent()
        notices.post(PushChannels.COMPUTERS, "alert", PushPresentation("Asleep", "", "Mac mini", PushChannels.COMPUTERS, quiet = false), "sealed", null)
        wall = Instant.parse("2027-01-29T10:00:00Z")
        assertTrue(store.remind())
        assertEquals(setOf("alert", PilotLightReminder.ID), manager.activeNotifications.map { it.tag }.toSet())
        owned = listOf(made.copy(autoRenewing = false))
        store.restore(asking = false)
        assertEquals(listOf("alert"), manager.activeNotifications.map { it.tag })
    }

    /** Android only: the free month's reminder makes Pilot Light's channel where the phone has none, as on a buyer's phone with none of the owner's own apps. */
    @Test
    fun testTheReminderMakesItsChannelWhereThereIsNone() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = context.getSystemService(NotificationManager::class.java)
        assertNull(manager.getNotificationChannel(PushChannels.PILOT_LIGHT))
        AndroidNotices(context).postReminder("Pilot Light: free till Feb 15", "Then it renews")
        val channel = manager.getNotificationChannel(PushChannels.PILOT_LIGHT)
        assertEquals(PushChannels.pilotLight, PushChannel(channel.name.toString(), channel.description, channel.group))
        assertEquals(PilotLightReminder.ID, manager.activeNotifications.single().tag)
    }

    /** Android only: a channel made again takes its new name, line and group, and a notification shows in the ember. */
    @Test
    fun testChannelsTakeTheirGroupAndNotificationsTheEmber() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = context.getSystemService(NotificationManager::class.java)
        // As a phone from before groups has it.
        manager.createNotificationChannel(android.app.NotificationChannel(PushChannels.COMPUTERS, "Computer asleep or offline", NotificationManager.IMPORTANCE_HIGH))
        val notices = AndroidNotices(context)
        notices.makeChannel(PushChannels.COMPUTERS, PushChannel("Offline alerts", "When a computer you leave on can’t be reached, and when it’s back", PushChannels.OVENLIGHT_GROUP))
        val channel = manager.getNotificationChannel(PushChannels.COMPUTERS)
        assertEquals("Offline alerts", channel.name)
        assertEquals("When a computer you leave on can’t be reached, and when it’s back", channel.description)
        assertEquals(PushChannels.OVENLIGHT_GROUP, channel.group)
        assertEquals("Ovenlight", manager.getNotificationChannelGroup(PushChannels.OVENLIGHT_GROUP).name)
        notices.post(PushChannels.COMPUTERS, "down 1", PushPresentation("Mac mini can’t be reached", "", "It may be asleep.", PushChannels.COMPUTERS, quiet = false), null, null)
        assertEquals(0xFFA8400C.toInt(), manager.activeNotifications.single().notification.color)
    }

    /** Android only: an app's notifications stack under one summary, as the iPhone stacks a thread, which sounds nothing itself and goes with them. */
    @Test
    fun testAnAppsNotificationsStackUnderOneSummary() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = context.getSystemService(NotificationManager::class.java)
        val notices = AndroidNotices(context)
        for (tag in listOf("a", "b")) notices.post("app", tag, PushPresentation("Bins", "Chores", "Tonight", "chores.t.ts.net", quiet = false), "sealed $tag", null)
        notices.post(PushChannels.COMPUTERS, "down 1", PushPresentation("Mac mini can’t be reached", "", "It may be asleep.", PushChannels.COMPUTERS, quiet = false), null, null)
        val summaries = { manager.activeNotifications.filter { it.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY != 0 } }
        val summary = summaries().single().notification
        assertEquals("one, for the app and not the sleep alert", "chores.t.ts.net", summary.group)
        assertEquals("it sounds nothing itself", android.app.Notification.GROUP_ALERT_CHILDREN, summary.groupAlertBehavior)
        // Where the group doesn't expand, a tap on the summary opens Ovenlight and no message.
        assertNotNull("a tap on the summary does something", summary.contentIntent)
        val opens = shadowOf(summary.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, opens.component?.className)
        assertNull("it opens no message", opens.action)
        notices.removeShown("chores.t.ts.net")
        assertEquals("the app's go, the sleep alert stays", listOf("down 1"), manager.activeNotifications.map { it.tag })
    }

    /** Another app's intent whose extras don't unparcel, as Android 10 to 12 read them all at once, opens nothing and doesn't crash Ovenlight. */
    @Test
    fun testAnIntentWhoseExtrasCantBeReadOpensNothing() {
        val unreadable = object : Intent(AndroidNotices.OPEN_NOTIFICATION) {
            override fun getStringExtra(name: String?): String? = throw BadParcelableException("ClassNotFoundException when unmarshalling: com.example.Bad")
        }
        assertNull(AndroidNotices.sealed(unreadable))
        assertEquals("sealed", AndroidNotices.sealed(Intent(AndroidNotices.OPEN_NOTIFICATION).putExtra(AndroidNotices.SEALED, "sealed")))
    }
}

/** A Pilot Light notification opened and shown, as `PushMessageTests` in PushTests.swift has it. */
class PushMessageTests {
    private val sealing = FakeSealing()
    private val key = sealing.newPushKey()
    private val appPlain =
        """{"v":1,"kind":"app","host":"chores.tailabc123.ts.net","app":"Chores","title":"Bins tonight","body":"Green bin out by 8. Thanks!","path":"/today","id":"a1","at":1760300000}"""
    private val downPlain = """{"v":1,"kind":"down","computer":"Riley's MacBook Pro","apps":["Chores","House Guide"],"id":"d1","at":1760300000}"""

    private fun message(json: String) = PushMessage.decode(json.toByteArray())!!

    /**
     * The connector's push vectors (connector/testdata/push/vectors.json) decode here as
     * testOpensWhatTheConnectorSealed in PushTests.swift reads them, so a field the connector
     * renames fails on Android too. Their sealed halves open through the Go core, in
     * android/core's TestOpensThePushVectors.
     */
    @Test
    fun testReadsTheConnectorsPushVectors() {
        val vectors = Json.parseToJsonElement(File(System.getProperty("ovenlight.pushVectors")!!).readText()).jsonObject
        val messages = vectors.getValue("vectors").jsonArray.map { message(it.jsonObject.getValue("plain").jsonPrimitive.content) }
        val app = messages[0]
        assertEquals("app", app.kind)
        assertEquals("chores.tailabc123.ts.net", app.host)
        assertEquals("Chores", app.app)
        assertEquals("Bins tonight", app.title)
        assertEquals("Green bin out by 8. Thanks!", app.body)
        assertEquals("/today", app.path)
        assertEquals(1_760_300_000L, app.at)
        val down = messages[1]
        assertEquals("Riley's MacBook Pro", down.computer)
        assertEquals(listOf("Chores", "House Guide"), down.apps)
        assertNull(down.more)
        val more = messages[2]
        assertEquals(listOf("A", "B", "C"), more.apps)
        assertEquals(2, more.more)
        assertEquals(
            "It may be asleep or offline, or its apps may need signing in to Tailscale again. A, B, C, and 2 more aren’t live until it’s back.",
            PushPresentation.of(more, Instant.ofEpochSecond(more.at), seenBefore = false)!!.body,
        )
        val held = messages[3]
        assertEquals("down", held.kind)
        assertEquals("MDEyMzQ1Njc4OTo7PD0-Pw", held.key)
        assertEquals(1_760_328_000L, held.until)
        val up = messages[4]
        assertEquals("up", up.kind)
        assertEquals("Studio Mac", up.computer)
        assertEquals("the all-clear names the alert it replaces", held.key, up.key)
        assertEquals("UFFSU1RVVldYWVpbXF1eXw", up.id)
        assertEquals(1_760_329_200L, up.at)
        assertNull(up.until)
        assertEquals("Studio Mac is back", PushPresentation.of(up, Instant.ofEpochSecond(up.at), seenBefore = false)!!.title)
    }

    @Test
    fun testAppMessagesShowUnderTheAppAndComeQuietlyWhenOld() {
        val sealedAt = Instant.ofEpochSecond(1_760_300_000)
        val app = message("""{"v": 1, "kind": "app", "host": "chores.example.ts.net", "app": "Chores", "title": "Bins", "body": "Tonight", "path": "/today", "id": "a", "at": 1760300000}""")
        assertEquals(PushPresentation("Bins", "Chores", "Tonight", "chores.example.ts.net", quiet = false), PushPresentation.of(app, sealedAt.plusSeconds(60), seenBefore = false))
        assertTrue(PushPresentation.of(app, sealedAt.plusSeconds(60), seenBefore = true)!!.quiet)
        assertTrue(PushPresentation.of(app, sealedAt.plusSeconds(25 * 3600), seenBefore = false)!!.quiet)

        assertNull("a newer version shows nothing", PushPresentation.of(message("""{"v": 2, "kind": "app", "host": "h", "title": "t", "id": "a", "at": 1}"""), Instant.now(), false))
        assertNull(PushPresentation.of(message("""{"v": 1, "kind": "live", "id": "a", "at": 1}"""), Instant.now(), false))
        assertNull(PushPresentation.of(message("""{"v": 1, "kind": "app", "host": "h", "title": "", "id": "a", "at": 1}"""), Instant.now(), false))
    }

    @Test
    fun testTheSleepAlertNamesTheComputerAndItsApps() {
        val sealedAt = Instant.ofEpochSecond(1_760_300_000)
        fun alert(apps: List<String>, more: Int = 0): PushPresentation {
            val json = JsonObject(
                mapOf(
                    "v" to JsonPrimitive(1), "kind" to JsonPrimitive("down"), "computer" to JsonPrimitive("Riley’s Mac"),
                    "apps" to JsonArray(apps.map(::JsonPrimitive)), "more" to JsonPrimitive(more), "id" to JsonPrimitive("d"), "at" to JsonPrimitive(1_760_300_000),
                ),
            )
            return PushPresentation.of(message(json.toString()), sealedAt.plusSeconds(11 * 60), seenBefore = false)!!
        }
        val one = alert(listOf("Chores"))
        assertEquals("Riley’s Mac can’t be reached", one.title)
        assertEquals("It may be asleep or offline, or its apps may need signing in to Tailscale again. Chores isn’t live until it’s back.", one.body)
        assertFalse(one.quiet)
        assertEquals("It may be asleep or offline, or its apps may need signing in to Tailscale again. Chores and House Guide aren’t live until it’s back.", alert(listOf("Chores", "House Guide")).body)
        assertEquals("It may be asleep or offline, or its apps may need signing in to Tailscale again. A, B, C, and 2 more aren’t live until it’s back.", alert(listOf("A", "B", "C", "D", "E")).body)
        assertEquals("It may be asleep or offline, or its apps may need signing in to Tailscale again. A and 1 more aren’t live until it’s back.", alert(listOf("A"), more = 1).body)
        assertEquals("It may be asleep or offline, or its apps may need signing in to Tailscale again. Your apps on it aren’t live until it’s back.", alert(emptyList()).body)
        assertEquals("a count past 999", "It may be asleep or offline, or its apps may need signing in to Tailscale again. A and 999 more aren’t live until it’s back.", alert(listOf("A"), more = Int.MAX_VALUE).body)

        val old = message("""{"v": 1, "kind": "down", "computer": "Mac", "apps": [], "id": "d", "at": 1760300000}""")
        assertTrue("an alert the relay sends again later interrupts nobody", PushPresentation.of(old, sealedAt.plusSeconds(54 * 60), seenBefore = false)!!.quiet)
    }

    /** The iPhone's content extension, as Android's handler: it opens, shows under the app, comes quietly the second time, and shows nothing it can't open. */
    @Test
    fun testRenderingOpensReplacesAndRemembers() = runTest {
        val notices = FakeNotices()
        val keys = listOf(PushKeys.AppKey("chores.tailabc123.ts.net", owner = true, key = key))
        val delivery = PushDelivery({ keys }, sealing, notices, PushSeen(MemoryStore()), { true }) {}
        val sealed = sealing.sealPush(appPlain, key)
        val now = Instant.ofEpochSecond(1_760_300_060)
        delivery.receive(mapOf("s" to sealed), now)
        val shown = notices.posted.single()
        assertEquals(PushPresentation("Bins tonight", "Chores", "Green bin out by 8. Thanks!", "chores.tailabc123.ts.net", quiet = false), shown.shown)
        assertEquals("only the sealed form stays, for a tap", sealed, shown.tap)
        assertEquals(PushRendering.TapTarget.App("chores.tailabc123.ts.net", "/today"), PushRendering.target(shown.tap, keys, sealing))

        delivery.receive(mapOf("s" to sealed), now.plusSeconds(5))
        val again = notices.posted.last()
        assertEquals("under the same ID, so it replaces itself", shown.id, again.id)
        assertTrue("the same message again comes quietly", again.shown.quiet)

        notices.posted.clear()
        PushDelivery({ emptyList() }, sealing, notices, PushSeen(MemoryStore()), { true }) {}.receive(mapOf("s" to sealed), now)
        delivery.receive(mapOf("s" to "AAAA"), now)
        assertEquals("without the key, or with a message it can't open, nothing shows", emptyList<FakeNotices.Posted>(), notices.posted)
    }

    /** A tap opens only what a key opens, and the sleep alert opens Pilot Light, not an app. Android's tap carries only the sealed message. */
    @Test
    fun testATapOpensOnlyWhatAKeyOpens() {
        val keys = listOf(PushKeys.AppKey("chores.tailabc123.ts.net", owner = true, key = key))
        assertNull(PushRendering.target(null, keys, sealing))
        assertNull(PushRendering.target("AAAA", keys, sealing))
        assertEquals("the sleep alert opens Pilot Light, not an app", PushRendering.TapTarget.PilotLight, PushRendering.target(sealing.sealPush(downPlain, key), keys, sealing))
        assertEquals("/today", (PushRendering.target(sealing.sealPush(appPlain, key), keys, sealing) as PushRendering.TapTarget.App).path)
    }

    /** A connector holds only its own apps' keys: a message that opens with one app's key but names another app's host is refused, as is a sleep alert from a shared app's. */
    @Test
    fun testAMessageOpensOnlyAsTheAppWhoseKeyOpensIt() {
        val app = sealing.sealPush(appPlain, key)
        val down = sealing.sealPush(downPlain, key)
        fun keys(host: String, owner: Boolean) = listOf(PushKeys.AppKey(host, owner, key))
        assertEquals("Bins tonight", PushRendering.open(app, keys("chores.tailabc123.ts.net", owner = false), sealing)?.title)
        assertNull("another app’s key", PushRendering.open(app, keys("bank.tailother.ts.net", owner = true), sealing))
        assertEquals("down", PushRendering.open(down, keys("chores.tailabc123.ts.net", owner = true), sealing)?.kind)
        assertNull("a shared app’s computer sends no sleep alert", PushRendering.open(down, keys("chores.tailabc123.ts.net", owner = false), sealing))
        // Of several keys, the one that opens the message decides.
        val others = listOf(PushKeys.AppKey("bank.tailother.ts.net", owner = true, key = sealing.newPushKey()))
        assertEquals("chores.tailabc123.ts.net", PushRendering.open(app, others + keys("chores.tailabc123.ts.net", owner = false), sealing)?.host)
    }

    @Test
    fun testSeenForgetsAfterADay() {
        val seen = PushSeen(MemoryStore())
        val now = Instant.ofEpochSecond(1_760_300_000)
        fun note(id: String, on: Instant) = seen.note(id, now.epochSecond, until = null, on)
        assertFalse(note("a", now))
        assertTrue(note("a", now.plusSeconds(60)))
        assertFalse(note("b", now))
        assertFalse("a day on, its ID is forgotten", note("a", now.plusSeconds(PushPresentation.appNews.inWholeSeconds + 120)))
    }

    /**
     * A sleep alert a relay sends again more than a day later, with the time it stamped a day
     * ahead, comes quietly: an ID stays seen while its message could still be news.
     */
    @Test
    fun testAnAlertReplayedWithItsTimeADayAheadComesQuietly() = runTest {
        val notices = FakeNotices()
        val keys = listOf(PushKeys.AppKey("chores.tailabc123.ts.net", owner = true, key = key))
        val delivery = PushDelivery({ keys }, sealing, notices, PushSeen(MemoryStore()), { true }) {}
        val t0 = 1_760_300_000L
        val down = sealing.sealPush("""{"v":1,"kind":"down","computer":"Mac","apps":[],"key":"k","id":"x","at":${t0 + 86_400}}""", key)
        delivery.receive(mapOf("s" to down), Instant.ofEpochSecond(t0))
        assertFalse("the alert sounds", notices.posted.single().shown.quiet)
        delivery.receive(mapOf("s" to down), Instant.ofEpochSecond(t0 + 86_400 + 60))
        assertEquals(2, notices.posted.size)
        assertTrue("its replay a day on comes quietly", notices.posted.last().shown.quiet)
    }

    /** The computer's own ID, which its `down` and `up` both carry. */
    private val computerKey = "k7Qm2xR9vT4nB8wZ1cY5aE"

    /**
     * The all-clear takes its computer's alert's place in the shade, quietly: both post under the
     * computer's key, with id 0, on the sleep alert's channel. One without a key shows nothing,
     * and another computer's leaves this one's alert alone.
     */
    @Test
    fun testAnUpReplacesItsComputersAlert() = runTest {
        val notices = FakeNotices()
        val keys = listOf(PushKeys.AppKey("chores.tailabc123.ts.net", owner = true, key = key))
        val delivery = PushDelivery({ keys }, sealing, notices, PushSeen(MemoryStore()), { true }) {}
        val now = Instant.ofEpochSecond(1_760_300_660)
        val down = """{"v":1,"kind":"down","computer":"Riley’s Mac","apps":["Chores"],"key":"$computerKey","id":"d1","at":1760300000}"""
        val up = """{"v":1,"kind":"up","computer":"Riley’s Mac","key":"$computerKey","id":"u1","at":1760301200}"""
        delivery.receive(mapOf("s" to sealing.sealPush(down, key)), now)
        assertFalse("the alert sounds", notices.posted.single().shown.quiet)
        delivery.receive(mapOf("s" to sealing.sealPush(up, key)), now.plusSeconds(600))
        assertEquals(
            "both under the computer's key, so the up replaces the alert",
            listOf(PushChannels.COMPUTERS to computerKey, PushChannels.COMPUTERS to computerKey), notices.posted.map { it.channel to it.id },
        )
        assertEquals(
            PushPresentation("Riley’s Mac is back", "", "Your apps on it are live again.", "computers", quiet = true),
            notices.posted.last().shown,
        )
        assertEquals("opening Pilot Light, with no app node", PushRendering.TapTarget.PilotLight to null, notices.posted.last().let { PushRendering.target(it.tap, keys, sealing) to it.node })

        notices.posted.clear()
        delivery.receive(mapOf("s" to sealing.sealPush("""{"v":1,"kind":"up","computer":"Riley’s Mac","id":"u2","at":1760301200}""", key)), now)
        assertEquals("an up with no key replaces nothing, so it shows nothing", emptyList<FakeNotices.Posted>(), notices.posted)
        val other = """{"v":1,"kind":"up","computer":"Studio","key":"Zz9Zz9Zz9Zz9Zz9Zz9Zz9Z","id":"u3","at":1760301200}"""
        delivery.receive(mapOf("s" to sealing.sealPush(other, key)), now)
        assertEquals("another computer's up, under its own key", "Zz9Zz9Zz9Zz9Zz9Zz9Zz9Z", notices.posted.single().id)
    }

    /** FCM doesn't promise order: an alert that comes after its newer all-clear leaves the all-clear in the shade, and doesn't sound. */
    @Test
    fun testALateAlertDoesntReplaceItsAllClear() = runTest {
        val notices = FakeNotices()
        val keys = listOf(PushKeys.AppKey("chores.tailabc123.ts.net", owner = true, key = key))
        val delivery = PushDelivery({ keys }, sealing, notices, PushSeen(MemoryStore()), { true }) {}
        val now = Instant.ofEpochSecond(1_760_301_300)
        val up = """{"v":1,"kind":"up","computer":"Riley’s Mac","key":"$computerKey","id":"u1","at":1760301200}"""
        val down = """{"v":1,"kind":"down","computer":"Riley’s Mac","apps":["Chores"],"key":"$computerKey","id":"d1","at":1760300000}"""
        delivery.receive(mapOf("s" to sealing.sealPush(up, key)), now)
        delivery.receive(mapOf("s" to sealing.sealPush(down, key)), now)
        assertEquals("the older alert posts nothing", listOf(PushChannels.COMPUTERS to computerKey), notices.posted.map { it.channel to it.id })
        assertTrue("the all-clear stays", notices.posted.single().shown.quiet)

        val next = """{"v":1,"kind":"down","computer":"Riley’s Mac","apps":["Chores"],"key":"$computerKey","id":"d2","at":1760302000}"""
        delivery.receive(mapOf("s" to sealing.sealPush(next, key)), now.plusSeconds(800))
        assertFalse("the next outage's alert still sounds", notices.posted.last().shown.quiet)
        assertEquals(2, notices.posted.size)
    }

    @Test
    fun testALateAllClearDoesntReplaceANewerAlert() = runTest {
        val notices = FakeNotices()
        val keys = listOf(PushKeys.AppKey("chores.tailabc123.ts.net", owner = true, key = key))
        val delivery = PushDelivery({ keys }, sealing, notices, PushSeen(MemoryStore()), { true }) {}
        val now = Instant.ofEpochSecond(1_760_302_100)
        val up = """{"v":1,"kind":"up","computer":"Riley’s Mac","key":"$computerKey","id":"u1","at":1760301200}"""
        val down = """{"v":1,"kind":"down","computer":"Riley’s Mac","apps":["Chores"],"key":"$computerKey","id":"d2","at":1760302000}"""
        delivery.receive(mapOf("s" to sealing.sealPush(down, key)), now)
        delivery.receive(mapOf("s" to sealing.sealPush(up, key)), now)
        assertEquals("the older all-clear posts nothing", 1, notices.posted.size)
        assertFalse("the newer alert stays", notices.posted.single().shown.quiet)

        // A check-in seals its alert and the all-clear it owes with the same at: the alert wins.
        val tied = FakeNotices()
        val same = PushDelivery({ keys }, sealing, tied, PushSeen(MemoryStore()), { true }) {}
        same.receive(mapOf("s" to sealing.sealPush(down, key)), now)
        same.receive(mapOf("s" to sealing.sealPush(up.replace("1760301200", "1760302000"), key)), now)
        assertEquals("an all-clear as old as the alert posts nothing", 1, tied.posted.size)
        assertFalse(tied.posted.single().shown.quiet)

        // The other way round, the alert replaces the all-clear it arrived after.
        val reversed = FakeNotices()
        val other = PushDelivery({ keys }, sealing, reversed, PushSeen(MemoryStore()), { true }) {}
        other.receive(mapOf("s" to sealing.sealPush(up.replace("1760301200", "1760302000"), key)), now)
        other.receive(mapOf("s" to sealing.sealPush(down, key)), now)
        assertEquals(2, reversed.posted.size)
        assertFalse("the alert is what the shade ends on", reversed.posted.last().shown.quiet)
    }

    /** A computer whose clock ran ahead, then was put right, still alerts: its message from the future counts as sent when it came. */
    @Test
    fun testAClockThatRanAheadDoesntHoldBackLaterAlerts() = runTest {
        val notices = FakeNotices()
        val keys = listOf(PushKeys.AppKey("chores.tailabc123.ts.net", owner = true, key = key))
        val delivery = PushDelivery({ keys }, sealing, notices, PushSeen(MemoryStore()), { true }) {}
        val now = Instant.ofEpochSecond(1_760_301_300)
        val ahead = """{"v":1,"kind":"up","computer":"Riley’s Mac","key":"$computerKey","id":"u1","at":${now.epochSecond + 3 * 86_400}}"""
        delivery.receive(mapOf("s" to sealing.sealPush(ahead, key)), now)
        val down = """{"v":1,"kind":"down","computer":"Riley’s Mac","apps":["Chores"],"key":"$computerKey","id":"d1","at":${now.epochSecond + 600}}"""
        delivery.receive(mapOf("s" to sealing.sealPush(down, key)), now.plusSeconds(700))
        assertEquals(2, notices.posted.size)
        assertFalse("the alert sounds", notices.posted.last().shown.quiet)
    }

    /**
     * A computer whose clock runs a few minutes ahead: an older alert that comes late leaves what
     * is newer in the shade, and doesn't sound, not itself as news.
     */
    @Test
    fun testALateAlertFromAClockAFewMinutesAheadStillShowsWhatIsNewer() = runTest {
        val notices = FakeNotices()
        val keys = listOf(PushKeys.AppKey("chores.tailabc123.ts.net", owner = true, key = key))
        val delivery = PushDelivery({ keys }, sealing, notices, PushSeen(MemoryStore()), { true }) {}
        val now = Instant.ofEpochSecond(1_760_301_300)
        val up = """{"v":1,"kind":"up","computer":"Riley’s Mac","key":"$computerKey","id":"u1","at":${now.epochSecond + 60}}"""
        val late = """{"v":1,"kind":"down","computer":"Riley’s Mac","apps":["Chores"],"key":"$computerKey","id":"d1","at":${now.epochSecond + 30}}"""
        delivery.receive(mapOf("s" to sealing.sealPush(up, key)), now)
        delivery.receive(mapOf("s" to sealing.sealPush(late, key)), now.plusSeconds(5))
        assertEquals("the older alert posts nothing", listOf(PushChannels.COMPUTERS to computerKey), notices.posted.map { it.channel to it.id })
        assertEquals("the all-clear stays", "Riley’s Mac is back", notices.posted.single().shown.title)
        assertTrue(notices.posted.single().shown.quiet)
    }

    /** Like the sleep alert, the all-clear opens only with an owner's key: a shared app's computer sends neither. */
    @Test
    fun testAnUpOpensOnlyUnderAnOwnersKey() {
        val up = sealing.sealPush("""{"v":1,"kind":"up","computer":"Riley’s Mac","key":"$computerKey","id":"u1","at":1760300000}""", key)
        fun keys(owner: Boolean) = listOf(PushKeys.AppKey("chores.tailabc123.ts.net", owner, key))
        assertEquals("up", PushRendering.open(up, keys(owner = true), sealing)?.kind)
        assertNull("a shared app's key", PushRendering.open(up, keys(owner = false), sealing))
        assertEquals("a tap on it opens Pilot Light, not an app", PushRendering.TapTarget.PilotLight, PushRendering.target(up, keys(owner = true), sealing))
        assertNull("nor under a shared app's key", PushRendering.target(up, keys(owner = false), sealing))
    }

    /**
     * An alert the relay held to the end of the owner's quiet hours is sealed at the last check-in,
     * hours before: it's news from its `until`, so it sounds. One whose `until` is before its `at`
     * counts from its `at`.
     */
    @Test
    fun testAnAlertHeldToTheEndOfQuietHoursSounds() {
        val at = 1_760_300_000L
        val until = at + 8 * 3600
        fun alert(until: Long?) = message(
            """{"v": 1, "kind": "down", "computer": "Mac", "apps": [], "key": "$computerKey", "id": "d", "at": $at${until?.let { ", \"until\": $it" }.orEmpty()}}""",
        )
        val sounds = Instant.ofEpochSecond(until + 11 * 60)
        assertFalse("held to the end of quiet hours", PushPresentation.of(alert(until), sounds, seenBefore = false)!!.quiet)
        assertTrue("without until, the same alert is old", PushPresentation.of(alert(null), sounds, seenBefore = false)!!.quiet)
        assertTrue("past until by more than 53 minutes", PushPresentation.of(alert(until), Instant.ofEpochSecond(until + 54 * 60), seenBefore = false)!!.quiet)
        assertTrue("an until before at counts from at", PushPresentation.of(alert(at - 3600), Instant.ofEpochSecond(at + 54 * 60), seenBefore = false)!!.quiet)
        assertFalse(PushPresentation.of(alert(at - 3600), Instant.ofEpochSecond(at + 52 * 60), seenBefore = false)!!.quiet)
    }

    /** As on the iPhone, only the sleep alert counts from its `until`: another message's far-future one doesn't keep it news. */
    @Test
    fun testOnlyTheSleepAlertCountsFromUntil() {
        val at = 1_760_300_000L
        val later = Instant.ofEpochSecond(at + 25 * 3600)
        val farOn = at + 30 * 24 * 3600
        val app = message("""{"v": 1, "kind": "app", "host": "chores.tailabc123.ts.net", "title": "Chores", "id": "a", "at": $at, "until": $farOn}""")
        val test = message("""{"v": 1, "kind": "test", "title": "Test", "id": "t", "at": $at, "until": $farOn}""")
        assertTrue("an app's message is news from its at", PushPresentation.of(app, later, seenBefore = false)!!.quiet)
        assertTrue("so is a test's", PushPresentation.of(test, later, seenBefore = false)!!.quiet)
    }

    /**
     * The sleep alert sounds for 53 minutes from its `at` ([PushPresentation.alertNews]).
     */
    @Test
    fun testAnAlertIsFreshForFiftyThreeMinutes() {
        val sealedAt = Instant.ofEpochSecond(1_760_300_000)
        val down = message("""{"v": 1, "kind": "down", "computer": "Mac", "apps": [], "key": "$computerKey", "id": "d", "at": 1760300000}""")
        assertFalse("inside the window", PushPresentation.of(down, sealedAt.plusSeconds(51 * 60), seenBefore = false)!!.quiet)
        assertFalse(PushPresentation.of(down, sealedAt.plusSeconds(52 * 60), seenBefore = false)!!.quiet)
        assertTrue(PushPresentation.of(down, sealedAt.plusSeconds(54 * 60), seenBefore = false)!!.quiet)
        assertTrue("shown already", PushPresentation.of(down, sealedAt.plusSeconds(60), seenBefore = true)!!.quiet)
    }

    /**
     * The phone keeps the owner's quiet hours too: an alert that arrives more than 5 minutes
     * before its `until`, from a relay that didn't hold it, comes quietly. Within 5 minutes of
     * it, it sounds.
     */
    @Test
    fun testAnAlertBeforeTheEndOfQuietHoursComesQuietly() {
        val at = 1_760_300_000L
        val until = at + 8 * 3600
        val alert = message("""{"v": 1, "kind": "down", "computer": "Mac", "apps": [], "key": "$computerKey", "id": "d", "at": $at, "until": $until}""")
        assertTrue("an hour into quiet hours", PushPresentation.of(alert, Instant.ofEpochSecond(at + 3600), seenBefore = false)!!.quiet)
        assertTrue("6 minutes before they end", PushPresentation.of(alert, Instant.ofEpochSecond(until - 6 * 60), seenBefore = false)!!.quiet)
        assertFalse("4 minutes before they end", PushPresentation.of(alert, Instant.ofEpochSecond(until - 4 * 60), seenBefore = false)!!.quiet)
        assertFalse("as they end", PushPresentation.of(alert, Instant.ofEpochSecond(until), seenBefore = false)!!.quiet)
    }

    /** An all-clear with no key would replace nothing: it shows nothing. */
    @Test
    fun testAnUpWithoutAKeyShowsNothing() {
        val at = Instant.ofEpochSecond(1_760_300_000)
        for (key in listOf("", ""","key":""""")) {
            val up = message("""{"v":1,"kind":"up","computer":"Riley’s Mac"$key,"id":"u1","at":1760300000}""")
            assertEquals(null, PushPresentation.of(up, at, seenBefore = false))
        }
        assertEquals(PushCopy.backTitle("Riley’s Mac"), PushPresentation.of(message("""{"v":1,"kind":"up","computer":"Riley’s Mac","key":"$computerKey","id":"u1","at":1760300000}"""), at, seenBefore = false)?.title)
    }
}
