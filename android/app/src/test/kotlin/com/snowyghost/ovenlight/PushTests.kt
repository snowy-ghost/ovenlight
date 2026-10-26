package com.snowyghost.ovenlight

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.net.URI
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

/** Android's notifications as a test sets them: allowed, with every channel open but those [blocked]. */
internal class FakeNotices : Notices {
    override var enabled = true
    val blocked = mutableSetOf<String>()
    val made = mutableMapOf<String, String>()
    val posted = mutableListOf<Posted>()

    data class Posted(val channel: String, val id: String, val shown: PushPresentation, val tap: String?)

    override fun allows(channel: String) = channel !in blocked

    override fun channels() = made.keys.toSet()

    override fun makeChannel(id: String, name: String) {
        made[id] = name
    }

    override fun removeChannel(id: String) {
        made.remove(id)
    }

    override fun post(channel: String, id: String, shown: PushPresentation, tap: String?) {
        posted += Posted(channel, id, shown, tap)
    }
}

/** Firebase as a test sets it: never contacted, counting each start and delete. */
internal class FakeAddress(override val available: Boolean = true) : PushAddress {
    var started = 0
    var deleted = 0

    override suspend fun token(): String? = if (available) "token-${++started}" else null

    override suspend fun delete() {
        deleted++
    }
}

/** Pilot Light's push keys and registrations, as `PushTests.swift` has them, with Firebase's token for the APNs one. */
class PushTests {
    @get:Rule
    val temp = TemporaryFolder()

    private val sealing = FakeSealing()
    private val keys by lazy { PushKeys(File(temp.root, "push-keys.json"), KeySeal.random(), sealing) }
    private val notices = FakeNotices()

    private fun registration(preferences: KeyValueStore = MemoryStore(), address: PushAddress = FakeAddress()): PushRegistration {
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        return PushRegistration(keys, preferences, nodes, CoroutineScope(Dispatchers.Unconfined), notices, address)
    }

    @Test
    fun testTheBody() {
        val body = PushRegistration.body("k", "ab12", alerts = false, sleep = true)
        val to = JsonObject(mapOf("fcm" to JsonObject(mapOf("token" to JsonPrimitive("ab12")))))
        assertEquals(
            JsonObject(mapOf("key" to JsonPrimitive("k"), "to" to to, "alerts" to JsonPrimitive(false), "wakes" to JsonPrimitive(true), "sleep" to JsonPrimitive(true))),
            json(body),
        )
        assertEquals("the same registration, byte for byte", body, PushRegistration.body("k", "ab12", alerts = false, sleep = true))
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
        assertNull(registration.token)
        val due = registration.due(app)
        val key = keys.key(app.host, owner = true, create = false)!!
        assertEquals(PushRegistration.body(keys.publicKey(key), null, alerts = true, sleep = true) to null, due)
        CopyMisses(preferences).note(CopyMisses.Kind.Old, app.host)
        assertEquals("and the copies missed since", CopyMisses.Counts(old = 1), registration(preferences).due(app)?.second)
    }

    @Test
    fun testPostingReadsTheConnectorsAnswer() = runTest {
        val body = PushRegistration.body("k", "ab12", alerts = true, sleep = true)
        val notFound = """{"error":"404 page not found","code":"not_found"}""".toByteArray()
        for ((answer, want) in listOf(
            FetchResponse(200, "{}".toByteArray()) to PushRegistration.Outcome.Registered(push = false),
            FetchResponse(200, """{"push":true}""".toByteArray()) to PushRegistration.Outcome.Registered(push = true),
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
        for ((host, owner) in listOf("chores.example.ts.net" to true, "gone.example.ts.net" to true, "guide.other.ts.net" to false)) {
            assertNotNull(keys.key(host, owner, create = true))
        }
        val gone = keys.key("gone.example.ts.net", owner = true, create = false)!!
        val kept = WebApp("Chores", URI("https://Chores.Example.ts.net./"))
        registration(preferences).sweep(keeping = listOf(kept), memberships = emptyList())
        assertEquals(listOf("chores.example.ts.net"), keys.all().map { it.host })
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
     * at the first that does, and its token and installation go once none does. Without the
     * project's settings it never starts.
     */
    @Test
    fun testFirebaseStartsOnlyOnceAConnectorHasSomethingToSend() = runTest {
        val preferences = MemoryStore()
        val address = FakeAddress()
        val push = registration(preferences, address)
        val chores = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val guide = WebApp("Guide", URI("https://guide.example.ts.net/"), discovered = true)
        push.replied(chores.host, push = false)
        assertEquals("no reply says push", 0, address.started)
        assertNull(push.token)
        push.replied(chores.host, push = true)
        assertEquals(1, address.started)
        assertEquals("token-1", push.token)
        val key = keys.key(chores.host, owner = true, create = true)!!
        assertEquals("each registration carries it", PushRegistration.body(keys.publicKey(key), "token-1", alerts = true, sleep = true), push.due(chores)?.first)
        push.replied(guide.host, push = true)
        assertEquals("started once", 1, address.started)
        push.replied(chores.host, push = false)
        assertEquals("one connector still has something to send", 0, address.deleted)
        assertEquals("token-1", registration(preferences, address).token)
        push.forget(guide, apps = listOf(chores))
        assertEquals("the last one went", 1, address.deleted)
        assertNull(push.token)
        assertEquals(emptySet<String>(), push.wantedHosts)
        assertEquals(PushRegistration.body(keys.publicKey(key), null, alerts = true, sleep = true), push.due(chores)?.first)

        push.replied(chores.host, push = true)
        push.tokenRefreshed("token-new")
        assertEquals("a new token replaces it", "token-new", push.token)
        push.sweep(keeping = listOf(guide), memberships = emptyList())
        assertEquals("an app gone at launch takes its reply with it", 2, address.deleted)
        assertNull(push.token)

        val unavailable = FakeAddress(available = false)
        val without = registration(MemoryStore(), unavailable)
        without.replied(chores.host, push = true)
        assertEquals("no project settings, no Firebase", 0, unavailable.started)
        assertNull(without.token)
    }

    /**
     * Android only: each app with a connector has a notification channel named after it, and an
     * owner's phone one for the sleep alert; each goes with its app.
     */
    @Test
    fun testChannelsComeAndGoWithTheApps() = runTest {
        val push = registration()
        val chores = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val guide = WebApp("House Guide", URI("https://guide.other.ts.net/"), membershipID = "m1", sharedBy = "Riley")
        val bookmark = WebApp("Docs", URI("https://docs.example.com/"))
        push.registerAll(listOf(guide, bookmark))
        assertEquals("a guest gets no sleep alert", mapOf(PushChannels.app(guide.host) to "House Guide"), notices.made)
        push.registerAll(listOf(chores, guide, bookmark))
        assertEquals(
            mapOf(PushChannels.app(chores.host) to "Chores", PushChannels.app(guide.host) to "House Guide", PushChannels.COMPUTERS to PushCopy.COMPUTERS_CHANNEL),
            notices.made,
        )
        push.forget(guide, apps = listOf(chores, bookmark))
        assertEquals(setOf(PushChannels.app(chores.host), PushChannels.COMPUTERS), notices.made.keys)
        push.registerAll(listOf(bookmark))
        assertEquals("the last owner's app takes the sleep alert's", emptyMap<String, String>(), notices.made)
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
        val delivery = PushDelivery({ keys.all() }, sealing, notices, PushSeen(MemoryStore())) { woken += it?.decodeToString() }
        val now = Instant.ofEpochSecond(1_760_300_060)
        val app = """{"v":1,"kind":"app","host":"$host","app":"Chores","title":"Bins tonight","body":"Green bin out by 8.","path":"/today","id":"a","at":1760300000}"""
        val sealed = sealing.sealPush(app, key)
        delivery.receive(mapOf("s" to sealed), now)
        val shown = PushPresentation("Bins tonight", "Chores", "Green bin out by 8.", host, quiet = false)
        assertEquals(listOf(FakeNotices.Posted(PushChannels.app(host), "a", shown, sealed)), notices.posted)
        val down = """{"v":1,"kind":"down","computer":"Riley’s Mac","apps":["Chores"],"id":"d","at":1760300000}"""
        delivery.receive(mapOf("s" to sealing.sealPush(down, key)), now)
        assertEquals("the sleep alert, on its own channel, opening no app", PushChannels.COMPUTERS to null, notices.posted.last().let { it.channel to it.tap })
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

    /** Android only: a keys file that can't be read is never written over, which would lose every key in it. */
    @Test
    fun testAnUnreadableKeysFileIsKept() {
        val file = File(temp.root, "keys.json").apply { writeText("{not json") }
        val keys = PushKeys(file, KeySeal.random(), sealing)
        assertNull(keys.key("chores.example.ts.net", owner = true, create = true))
        keys.delete("chores.example.ts.net")
        assertEquals("{not json", file.readText())
    }
}

/** Android only: the push keys' Keystore key, through a stand-in for Keystore. */
@RunWith(AndroidJUnit4::class)
class PushKeySealTests {
    /** It has no lock limit, so a locked phone opens a wake's revocation, and it's made once there is none. */
    @Test
    fun testThePushKeysKeyWorksWhileLocked() = StandInKeystore().use { keystore ->
        val file = File.createTempFile("push-keys", ".json").also { it.delete() }
        try {
            val keys = PushKeys(file, KeystorePushSeal(), FakeSealing())
            val key = keys.key("chores.example.ts.net", owner = true, create = true)!!
            val spec = keystore.specs.single()
            assertFalse("works while locked", spec.isUnlockedDeviceRequired)
            assertTrue(spec.blockModes.contentEquals(arrayOf("GCM")))
            assertArrayEquals(key, PushKeys(file, KeystorePushSeal(), FakeSealing()).key("chores.example.ts.net", owner = true, create = false))
            assertNotNull(keys.key("guide.other.ts.net", owner = false, create = true))
            assertEquals("one Keystore key for every push key", 1, keystore.specs.size)
        } finally {
            file.delete()
        }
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
        assertEquals("It may be asleep or offline. Chores isn’t live until it’s back.", one.body)
        assertFalse(one.quiet)
        assertEquals("It may be asleep or offline. Chores and House Guide aren’t live until it’s back.", alert(listOf("Chores", "House Guide")).body)
        assertEquals("It may be asleep or offline. A, B, C, and 2 more aren’t live until it’s back.", alert(listOf("A", "B", "C", "D", "E")).body)
        assertEquals("It may be asleep or offline. A and 1 more aren’t live until it’s back.", alert(listOf("A"), more = 1).body)
        assertEquals("It may be asleep or offline. Your apps on it aren’t live until it’s back.", alert(emptyList()).body)

        val old = message("""{"v": 1, "kind": "down", "computer": "Mac", "apps": [], "id": "d", "at": 1760300000}""")
        assertTrue("an alert the relay sends again later interrupts nobody", PushPresentation.of(old, sealedAt.plusSeconds(31 * 60), seenBefore = false)!!.quiet)
    }

    /** The iPhone's content extension, as Android's handler: it opens, shows under the app, comes quietly the second time, and shows nothing it can't open. */
    @Test
    fun testRenderingOpensReplacesAndRemembers() = runTest {
        val notices = FakeNotices()
        val keys = listOf(PushKeys.AppKey("chores.tailabc123.ts.net", owner = true, key = key))
        val delivery = PushDelivery({ keys }, sealing, notices, PushSeen(MemoryStore())) {}
        val sealed = sealing.sealPush(appPlain, key)
        val now = Instant.ofEpochSecond(1_760_300_060)
        delivery.receive(mapOf("s" to sealed), now)
        val shown = notices.posted.single()
        assertEquals(PushPresentation("Bins tonight", "Chores", "Green bin out by 8. Thanks!", "chores.tailabc123.ts.net", quiet = false), shown.shown)
        assertEquals("only the sealed form stays, for a tap", sealed, shown.tap)
        assertEquals("chores.tailabc123.ts.net" to "/today", PushRendering.target(shown.tap, keys, sealing))

        delivery.receive(mapOf("s" to sealed), now.plusSeconds(5))
        val again = notices.posted.last()
        assertEquals("under the same ID, so it replaces itself", "a1", again.id)
        assertTrue("the same message again comes quietly", again.shown.quiet)

        notices.posted.clear()
        PushDelivery({ emptyList() }, sealing, notices, PushSeen(MemoryStore())) {}.receive(mapOf("s" to sealed), now)
        delivery.receive(mapOf("s" to "AAAA"), now)
        assertEquals("without the key, or with a message it can't open, nothing shows", emptyList<FakeNotices.Posted>(), notices.posted)
    }

    /** A tap opens only what a key opens, and the sleep alert opens no app. Android's tap carries only the sealed message. */
    @Test
    fun testATapOpensOnlyWhatAKeyOpens() {
        val keys = listOf(PushKeys.AppKey("chores.tailabc123.ts.net", owner = true, key = key))
        assertNull(PushRendering.target(null, keys, sealing))
        assertNull(PushRendering.target("AAAA", keys, sealing))
        assertNull("the sleep alert opens Ovenlight, not an app", PushRendering.target(sealing.sealPush(downPlain, key), keys, sealing))
        assertEquals("/today", PushRendering.target(sealing.sealPush(appPlain, key), keys, sealing)?.second)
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
        assertFalse(seen.note("a", now))
        assertTrue(seen.note("a", now.plusSeconds(60)))
        assertFalse(seen.note("b", now))
        assertFalse("a day on, its ID is forgotten", seen.note("a", now.plusSeconds(PushPresentation.appNews.inWholeSeconds + 120)))
    }
}
