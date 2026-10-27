package com.snowyghost.ovenlight

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The connector's mailbox vectors (connector/testdata/mailbox/vectors.json): its manifests'
 * JSON, sealed again here by [FakeSealing], and its sealed body with the key that opens it.
 */
internal object MailboxVectors {
    private val json = Json.parseToJsonElement(File(System.getProperty("ovenlight.mailboxVectors")!!).readText()).jsonObject

    fun plain(kind: String): ByteArray =
        json.getValue("manifests").jsonArray.map { it.jsonObject }.first { it.string("kind") == kind }.getValue("plain").jsonPrimitive.content.toByteArray()

    /** The ID of the person the copy was built for. */
    val person = Json.parseToJsonElement(plain("copy").decodeToString()).jsonObject.getValue("whoami").jsonObject.string("userId")!!

    private val body = json.getValue("body").jsonObject
    val bodyPlain = body.getValue("plain").jsonPrimitive.content
    val bodySHA256 = body.getValue("sha256").jsonPrimitive.content
    val bodySealed: ByteArray = Base64.getDecoder().decode(body.getValue("sealed").jsonPrimitive.content)

    /** Where the vectors' copy names its one body. */
    const val CHUNK = "AAECAwQFBgcICQoLDA0ODw"

    /**
     * One of the starter vector's fields: authKey, keyHash, host, signingKey, name, key, plain,
     * object, forged, invite, and authKey2, invite2 and key2 for a second invite, whose key seals
     * `resealed`: the starter sealed again, still naming `invite`.
     */
    fun starter(field: String): String = json.getValue("starter").jsonObject.getValue(field).jsonPrimitive.content
}

private const val host = "chores.tailabc123.ts.net"
private const val relay = "https://relay.test/"

/** The relay, as each path answers. Reads past a request's cap are no answer, as TailnetCore's. */
private class StubRelay {
    val answers = mutableMapOf<String, FetchResponse>()
    val seen = mutableListOf<Request>()

    val send: Send = { request ->
        seen += request
        answers[request.url.encodedPath]?.takeIf { it.body.size <= (request.tag(CopyFetcher.Cap::class.java)?.bytes ?: Long.MAX_VALUE) }
    }
}

/**
 * A relay on this computer's loopback, over plain HTTP: [answers] by path, and for a path in
 * [dribbled], headers that promise more than comes, then one byte every 200 ms, so no read waits
 * long enough to time out. [heads] are the requests' header lines, as they came.
 */
private class DribblingRelay : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val sockets = CopyOnWriteArrayList<Socket>()
    val answers = ConcurrentHashMap<String, ByteArray>()
    val heads = CopyOnWriteArrayList<List<String>>()

    @Volatile
    var dribbled: Set<String> = emptySet()
    val url = "http://127.0.0.1:${server.localPort}/"

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                sockets += socket
                thread(isDaemon = true) { runCatching { answer(socket) } }
            }
        }
    }

    private fun answer(socket: Socket) = socket.use {
        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val path = input.readLine().split(" ")[1]
        heads += generateSequence { input.readLine().takeIf { it.isNotEmpty() } }.toList()
        val out = socket.getOutputStream()
        if (path in dribbled) {
            out.write("HTTP/1.1 200 OK\r\nContent-Length: 100000\r\n\r\n".toByteArray())
            while (true) {
                out.write('x'.code)
                out.flush()
                Thread.sleep(200)
            }
        }
        val body = answers[path]
        val head = if (body == null) "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n" else "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n"
        out.write("${head}Connection: close\r\n\r\n".toByteArray())
        body?.let(out::write)
        out.flush()
    }

    override fun close() {
        server.close()
        sockets.forEach { runCatching { it.close() } }
    }
}

/**
 * Pilot Light's mailbox, as `MailboxTests.swift` has it: the manifest and body checks, rollback,
 * revocations fetched and carried by a wake, staging while locked, and the relay's redirects.
 */
class MailboxTests {
    private lateinit var root: File
    private val sealing = FakeSealing()
    private lateinit var seal: Switch
    private lateinit var store: CopyStore
    private lateinit var mailbox: Mailbox
    private lateinit var target: Mailbox.Target
    private val relayStub = StubRelay()
    private val storeID = UUID.randomUUID()
    private val key = sealing.newPushKey()

    /** A day after the vectors' copy was made. */
    private val now = AdminAPI.parseDate("2026-10-24T08:00:00Z")!!

    /** The phone's seal, which can refuse as a locked phone's or a missing key does. */
    private class Switch(key: SecretKey) : KeySeal(key) {
        var refusing = false

        override fun seal(plain: ByteArray, name: String): ByteArray = if (refusing) throw GeneralSecurityException() else super.seal(plain, name)

        override fun open(sealed: ByteArray, name: String): ByteArray = if (refusing) throw GeneralSecurityException() else super.open(sealed, name)
    }

    @Before
    fun setUp() {
        root = Files.createTempDirectory("mailbox").toFile()
        seal = Switch(SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "AES"))
        store = CopyStore(File(root, "copies"), seal)
        mailbox = Mailbox(relay, relayStub.send, store, MailboxLedger(File(root, "mailbox.json")), File(root, "staged"), sealing)
        target = Mailbox.Target(host, storeID, "/", key, sealing.slotName(sealing.publicKey(key)))
        relayStub.answers.clear()
        relayStub.answers["/v1/box/c/${MailboxVectors.CHUNK}"] = FetchResponse(200, MailboxVectors.bodySealed)
        serve("copy")
    }

    @After
    fun tearDown() {
        dribbling?.close()
        root.deleteRecursively()
    }

    private var dribbling: DribblingRelay? = null

    private fun serve(kind: String, etag: String = "\"1\"") {
        relayStub.answers["/v1/box/m/${target.slot}"] = FetchResponse(200, sealing.seal(MailboxVectors.plain(kind), key), mapOf("ETag" to etag))
    }

    private fun bodyText(): String? = store.copy(storeID, now)?.let { copy -> copy.body(copy.manifest.entries[0])?.decodeToString() }

    @Test
    fun testBringsTheCopyAndChecksEachBody() = runTest {
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        assertEquals(MailboxVectors.bodyPlain, bodyText())
        assertEquals("Sam", store.copy(storeID, now)?.whoami?.get("user")?.jsonPrimitive?.content)
        relayStub.answers["/v1/box/m/${target.slot}"] = FetchResponse(304)
        assertEquals(Mailbox.Outcome.Unchanged, mailbox.refresh(target, unlocked = true, now))
        assertEquals("asked with its ETag", "\"1\"", relayStub.seen.last().header("If-None-Match"))
    }

    /** A body is read only up to its manifest's size plus its nonce and tag. */
    @Test
    fun testReadsAreCapped() = runTest {
        relayStub.answers["/v1/box/c/${MailboxVectors.CHUNK}"] = FetchResponse(200, MailboxVectors.bodySealed + 0.toByte())
        assertEquals(Mailbox.Outcome.Failed, mailbox.refresh(target, unlocked = true, now))
        assertNull(store.copy(storeID, now))
    }

    /** A tampered body fails its tag, and the copy isn't taken. */
    @Test
    fun testATamperedBodyIsRefused() = runTest {
        val tampered = MailboxVectors.bodySealed.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        relayStub.answers["/v1/box/c/${MailboxVectors.CHUNK}"] = FetchResponse(200, tampered)
        assertEquals(Mailbox.Outcome.Failed, mailbox.refresh(target, unlocked = true, now))
        assertNull(store.copy(storeID, now))
    }

    /** A 404 says only that the relay has nothing, and never wipes a copy. */
    @Test
    fun testNothingThereWipesNothing() = runTest {
        mailbox.refresh(target, unlocked = true, now)
        relayStub.answers["/v1/box/m/${target.slot}"] = FetchResponse(404, """{"error":"Not found.","code":"not_found"}""".toByteArray())
        assertEquals(Mailbox.Outcome.None, mailbox.refresh(target, unlocked = true, now))
        assertNotNull(store.copy(storeID, now))
    }

    @Test
    fun testBothRevocationsWipeTheCopy() = runTest {
        for ((kind, outcome) in listOf("removed" to Mailbox.Outcome.Removed, "off" to Mailbox.Outcome.Off)) {
            tearDown()
            setUp()
            mailbox.refresh(target, unlocked = true, now)
            assertNotNull(store.copy(storeID, now))
            serve(kind, etag = "\"2\"")
            assertEquals(kind, outcome, mailbox.refresh(target, unlocked = true, now))
            assertNull(kind, store.copy(storeID, now))
        }
    }

    /** An older manifest is refused, even once the copy it would replace is gone: the highest `seq` is kept outside the copy folder. */
    @Test
    fun testRollbackIsRefusedEvenAfterAWipe() = runTest {
        serve("off", etag = "\"3\"")
        assertEquals(Mailbox.Outcome.Off, mailbox.refresh(target, unlocked = true, now))
        serve("copy", etag = "\"4\"")
        assertEquals(Mailbox.Outcome.Refused, mailbox.refresh(target, unlocked = true, now))
        assertNull(store.copy(storeID, now))
        store.remove(storeID)
        assertEquals(Mailbox.Outcome.Refused, mailbox.refresh(target, unlocked = true, now))
        val restarted = Mailbox(relay, relayStub.send, store, MailboxLedger(File(root, "mailbox.json")), File(root, "staged"), sealing)
        assertEquals("and after a restart", Mailbox.Outcome.Refused, restarted.refresh(target, unlocked = true, now))
    }

    /** A wake's record is taken as a fetched one, with no network: a copy in its place and one no newer than the highest taken are refused. */
    @Test
    fun testAWakesRecordRevokesWithoutTheNetwork() = runTest {
        mailbox.refresh(target, unlocked = true, now)
        relayStub.answers.clear()
        assertEquals(Mailbox.Outcome.Refused, mailbox.revoke(sealing.seal(MailboxVectors.plain("copy"), key), target, now))
        assertNotNull(store.copy(storeID, now))
        assertEquals(Mailbox.Outcome.Removed, mailbox.revoke(sealing.seal(MailboxVectors.plain("removed"), key), target, now))
        assertNull(store.copy(storeID, now))
        assertEquals("newer", Mailbox.Outcome.Off, mailbox.revoke(sealing.seal(MailboxVectors.plain("off"), key), target, now))
        assertEquals(Mailbox.Outcome.Refused, mailbox.revoke(sealing.seal(MailboxVectors.plain("removed"), key), target, now))
    }

    /**
     * A wake's record opens with the key of the app it's for: `removed` ends a guest's access, as
     * a fetched one does, `off` takes only the copy, and one sealed to a key this phone doesn't
     * hold or made before the copy here does nothing. The registry's removal takes the app's key
     * with it (testARemovedAppsKeyGoesUnlessAnotherAppKeepsIt).
     */
    @Test
    fun testAWakesRecordFindsItsApp() = runTest {
        val host = "wake.tailabc123.ts.net"
        val app = WebApp("Chores", URI("https://$host/"), membershipID = "m1", sharedBy = "Riley")
        val keys = PushKeys(File(root, "push-keys.json"), KeySeal.random(), sealing)
        val ended = mutableListOf<WebApp>()
        val refresh = MailboxRefresh(mailbox, keys, sealing, store, apps = { listOf(app) }, accessEnded = { ended += it }, backgroundScope, hasPilotLight = { true })
        val key = keys.key(host, owner = false, create = true)!!
        fun record(kind: String, seq: Long, made: String = "2026-10-23T18:31:00Z", to: ByteArray = key) = sealing.seal(
            JsonObject(
                mapOf(
                    "version" to JsonPrimitive(1), "kind" to JsonPrimitive(kind), "host" to JsonPrimitive(host), "seq" to JsonPrimitive(seq),
                    "made" to JsonPrimitive(made), "entries" to JsonArray(emptyList()),
                ),
            ).toString().toByteArray(),
            to,
        )
        assertNull("a key this phone doesn't hold", refresh.revoke(record("removed", 1, to = sealing.newPushKey())))
        assertEquals(Mailbox.Outcome.Off, refresh.revoke(record("off", 1)))
        assertEquals("off takes only the copy", emptyList<WebApp>(), ended)
        commitDirect(made = "2026-10-23T18:40:00Z", into = app.dataStoreID)
        assertEquals(Mailbox.Outcome.Refused, refresh.revoke(record("removed", 2, made = "2026-10-23T18:35:00Z")))
        assertEquals("access kept", emptyList<WebApp>(), ended)
        assertNotNull(store.copy(app.dataStoreID, now))
        assertEquals(Mailbox.Outcome.Removed, refresh.revoke(record("removed", 3, made = "2026-10-23T18:45:00Z")))
        assertEquals("access ended", listOf(app), ended)
        assertNull(store.copy(app.dataStoreID, now))
    }

    /** A wake from Firebase carrying an off record wipes the copy it names, as Android's push handler hands it to the mailbox. */
    @Test
    fun testAWakesRecordWipesACopy() = runTest {
        val host = "wake.tailabc123.ts.net"
        val app = WebApp("Chores", URI("https://$host/"), membershipID = "m1", sharedBy = "Riley")
        val keys = PushKeys(File(root, "push-keys.json"), KeySeal.random(), sealing)
        val refresh = MailboxRefresh(mailbox, keys, sealing, store, apps = { listOf(app) }, accessEnded = {}, backgroundScope, hasPilotLight = { true })
        val key = keys.key(host, owner = false, create = true)!!
        val record = sealing.seal(
            JsonObject(
                mapOf(
                    "version" to JsonPrimitive(1), "kind" to JsonPrimitive("off"), "host" to JsonPrimitive(host), "seq" to JsonPrimitive(1),
                    "made" to JsonPrimitive("2026-10-23T18:45:00Z"), "entries" to JsonArray(emptyList()),
                ),
            ).toString().toByteArray(),
            key,
        )
        val notices = FakeNotices()
        val delivery = PushDelivery({ keys.all() }, sealing, notices, PushSeen(MemoryStore())) { it?.let { record -> refresh.revoke(record) } }
        commitDirect(made = "2026-10-23T18:40:00Z", into = app.dataStoreID)
        assertNotNull(store.copy(app.dataStoreID, now))
        delivery.receive(mapOf("w" to "1", "r" to Base64.getEncoder().encodeToString(record)), now)
        assertNull("the copy is gone", store.copy(app.dataStoreID, now))
        assertEquals("and nothing shows", emptyList<FakeNotices.Posted>(), notices.posted)
    }

    /**
     * A wake's `removed` record is taken, with what was staged for the copy, for an app whose
     * computer this phone doesn't remember as having Pilot Light: only asks of the mailbox wait
     * for that ([testTheMailboxIsAskedOnlyForAComputerWithPilotLight]), never what a wake brings.
     */
    @Test
    fun testAWakesRevocationIsTakenWithoutPilotLightRemembered() = runTest {
        val app = WebApp("Chores", URI("https://$host/"), membershipID = "m1", sharedBy = "Riley", dataStoreID = storeID)
        val keys = PushKeys(File(root, "push-keys.json"), KeySeal.random(), sealing)
        val ended = mutableListOf<WebApp>()
        val refresh = MailboxRefresh(mailbox, keys, sealing, store, apps = { listOf(app) }, accessEnded = { ended += it }, backgroundScope, hasPilotLight = { false })
        val key = keys.key(host, owner = false, create = true)!!
        val target = refresh.target(app)!!
        relayStub.answers["/v1/box/m/${target.slot}"] = FetchResponse(200, sealing.seal(MailboxVectors.plain("copy"), key), mapOf("ETag" to "\"1\""))
        assertEquals(Mailbox.Outcome.Staged, mailbox.refresh(target, unlocked = false, now))
        assertNull("the mailbox isn't asked", refresh.fetch(app))
        val delivery = PushDelivery({ keys.all() }, sealing, FakeNotices(), PushSeen(MemoryStore())) { it?.let { record -> refresh.revoke(record) } }
        delivery.receive(mapOf("w" to "1", "r" to Base64.getEncoder().encodeToString(sealing.seal(MailboxVectors.plain("removed"), key))), now)
        assertFalse("what was staged is gone", mailbox.hasStaged(storeID))
        assertEquals("access ended", listOf(app), ended)
    }

    /**
     * The mailbox is asked for an app's copy, at a look, on a wake or as the app gives up on its
     * computer, only while that computer's last answer to a registration said it has Pilot Light
     * (`notifies`), remembered across launches and through an answer that never came or failed,
     * and forgotten with the app, or at launch for one gone. A computer without
     * it keeps nothing there, and each ask would tell the relay this phone's address and when
     * its computer is down.
     */
    @Test
    fun testTheMailboxIsAskedOnlyForAComputerWithPilotLight() = runTest {
        val app = WebApp("Chores", URI("https://$host/"), discovered = true, dataStoreID = storeID)
        val preferences = MemoryStore()
        val keys = PushKeys(File(root, "push-keys.json"), KeySeal.random(), sealing)
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(root, "Ovenlight")), File(root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        fun registration() = PushRegistration(keys, preferences, nodes, CoroutineScope(Dispatchers.Unconfined), FakeNotices(), FakeAddress())
        fun refresh(push: PushRegistration) = MailboxRefresh(mailbox, keys, sealing, store, apps = { listOf(app) }, accessEnded = {}, backgroundScope, push::hasPilotLight)
        val push = registration()
        // Its registration made the key its connector seals copies to.
        keys.key(host, owner = true, create = true)
        assertNull("no answer yet", refresh(push).fetch(app))
        push.replied(host, push = false, notifies = false)
        assertNull("a computer without Pilot Light", refresh(push).fetch(app))
        assertEquals(emptyList<Request>(), relayStub.seen)

        push.replied(host, push = false, notifies = true)
        assertNotNull(refresh(push).fetch(app))
        assertNotNull("and at the next launch", refresh(registration()).fetch(app))
        // No answer, or the connector's own failure, says nothing of its Pilot Light.
        for (answer in listOf(null, FetchResponse(500))) {
            val answered = CompletableDeferred<Unit>()
            PushRegistration(keys, preferences, nodes, backgroundScope, FakeNotices(), FakeAddress()).registerIfDue(app) { { answer.also { answered.complete(Unit) } } }
            answered.await()
            assertNotNull(answer?.status?.toString() ?: "no answer", refresh(push).fetch(app))
        }
        assertEquals(List(4) { "/v1/box/m/${sealing.slotName(sealing.publicKey(keys.key(host, owner = true, create = false)!!))}" }, relayStub.seen.map { it.url.encodedPath })
        push.replied(host, push = false, notifies = false)
        assertNull("its Pilot Light ended", refresh(push).fetch(app))
        assertEquals(4, relayStub.seen.size)

        // A connector from before Pilot Light answers its route with a 404 `not_found`.
        push.replied(host, push = false, notifies = true)
        val answered = CompletableDeferred<Unit>()
        val notFound = FetchResponse(404, """{"error":"404 page not found","code":"not_found"}""".toByteArray(), mapOf("Ovenlight-Error" to "not_found"))
        PushRegistration(keys, preferences, nodes, backgroundScope, FakeNotices(), FakeAddress()).registerIfDue(app) { { notFound.also { answered.complete(Unit) } } }
        answered.await()
        assertNull("a computer without Pilot Light at all", refresh(push).fetch(app))
        assertEquals(4, relayStub.seen.size)

        push.replied(host.uppercase(), push = false, notifies = true)
        push.replied("gone.tailabc123.ts.net", push = false, notifies = true)
        push.sweep(keeping = listOf(app), memberships = emptyList())
        assertTrue(registration().hasPilotLight(host))
        assertFalse("an app gone at launch", registration().hasPilotLight("gone.tailabc123.ts.net"))
        push.forget(app, apps = emptyList())
        assertFalse("forgotten with the app", registration().hasPilotLight(host))
    }

    /** While the phone is locked, the sealed objects wait, and the copy is committed once it's unlocked, without the network. */
    @Test
    fun testStagesWhileLocked() = runTest {
        assertEquals(Mailbox.Outcome.Staged, mailbox.refresh(target, unlocked = false, now))
        assertNull(store.copy(storeID, now))
        assertTrue(mailbox.hasStaged(storeID))
        relayStub.answers.clear()
        assertEquals(Mailbox.Outcome.Updated, mailbox.finishStaged(target, now))
        assertEquals(MailboxVectors.bodyPlain, bodyText())
        assertFalse(mailbox.hasStaged(storeID))
    }

    /**
     * A copy older than a copy may be kept is refused, so the relay can't serve the last one
     * again once it's deleted here. The same one is taken again while it's young, as after Clear
     * Data.
     */
    /**
     * A relay that sends a byte now and then, inside the session's timeout, is given up on at
     * each object's ceiling, so the store's fetch slot comes free.
     */
    @Test
    fun testADribblingRelayIsGivenUpOn() = runBlocking {
        val relay = DribblingRelay().also { dribbling = it }
        relay.answers["/v1/box/m/${target.slot}"] = sealing.seal(MailboxVectors.plain("copy"), key)
        relay.answers["/v1/box/c/${MailboxVectors.CHUNK}"] = MailboxVectors.bodySealed
        val session = PilotLightRelay.session(relay.url, bodyWithin = 2.seconds, objectWithin = 1.seconds)
        val mailbox = Mailbox(relay.url, session, store, MailboxLedger(File(root, "slow.json")), File(root, "slow"), sealing)
        relay.dribbled = setOf("/v1/box/m/${target.slot}")
        var start = TimeSource.Monotonic.markNow()
        assertEquals(Mailbox.Outcome.Failed, mailbox.refresh(target, unlocked = true, now))
        assertTrue(start.elapsedNow() < 4.seconds)
        relay.dribbled = setOf("/v1/box/c/${MailboxVectors.CHUNK}")
        start = TimeSource.Monotonic.markNow()
        assertEquals(Mailbox.Outcome.Failed, mailbox.refresh(target, unlocked = true, now))
        assertTrue("a body gets its own, longer ceiling", start.elapsedNow() >= 2.seconds)
        assertTrue(start.elapsedNow() < 5.seconds)
        assertNull(store.copy(storeID, now))
    }

    /** Every request to the relay names only Ovenlight, not the library that sends it or its version. */
    @Test
    fun testTheRelaySessionSendsAFixedUserAgent() = runBlocking {
        val relay = DribblingRelay().also { dribbling = it }
        relay.answers["/v1/box/m/${target.slot}"] = sealing.seal(MailboxVectors.plain("copy"), key)
        relay.answers["/v1/box/c/${MailboxVectors.CHUNK}"] = MailboxVectors.bodySealed
        val mailbox = Mailbox(relay.url, PilotLightRelay.session(relay.url), store, MailboxLedger(File(root, "agent.json")), File(root, "agent"), sealing)
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        assertEquals("a manifest and a body", 2, relay.heads.size)
        for (head in relay.heads) assertEquals(listOf("User-Agent: Ovenlight"), head.filter { it.startsWith("User-Agent:", ignoreCase = true) })
    }

    @Test
    fun testAReplayedCopyPastItsAgeIsRefused() = runTest {
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        store.remove(storeID)
        val hourLater = now.plusSeconds(3600)
        assertEquals("the same seq, with the copy gone", Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, hourLater))
        val later = hourLater.plusMillis(CopyStore.maxAge.inWholeMilliseconds)
        assertNull("deleted at its age", store.copy(storeID, later))
        assertEquals(Mailbox.Outcome.Refused, mailbox.refresh(target, unlocked = true, later))
        assertNull(store.copy(storeID, later))
    }

    /**
     * A mailbox copy ages from when its computer made it, not from when it came: one the relay
     * withheld or replays lasts no longer than one fetched from the computer that day.
     */
    @Test
    fun testAMailboxCopyAgesFromWhenItWasMade() = runTest {
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        val made = Instant.parse("2026-10-23T18:30:00Z")
        assertEquals(made, store.stamp(storeID, now)?.fetched)
        val end = made.plusMillis(CopyStore.maxAge.inWholeMilliseconds)
        assertNotNull(store.copy(storeID, end.minusSeconds(1)))
        assertNull(store.copy(storeID, end))
    }

    /**
     * An ETag no request header can carry is never kept or sent: a request with it couldn't be
     * made, and the slot would never be asked again.
     */
    @Test
    fun testAnETagNoHeaderCanCarryIsDropped() = runTest {
        serve("copy", etag = "\"caf\u00e9\"")
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        relayStub.answers["/v1/box/m/${target.slot}"] = FetchResponse(304)
        assertEquals(Mailbox.Outcome.Unchanged, mailbox.refresh(target, unlocked = true, now))
        assertNull(relayStub.seen.last().header("If-None-Match"))
    }

    /** A revocation, by wake or fetched, takes what was staged for the copy too: it would otherwise wait as ciphertext for good. */
    @Test
    fun testARevocationTakesWhatWasStaged() = runTest {
        assertEquals(Mailbox.Outcome.Staged, mailbox.refresh(target, unlocked = false, now))
        assertEquals(Mailbox.Outcome.Removed, mailbox.revoke(sealing.seal(MailboxVectors.plain("removed"), key), target, now))
        assertFalse("by wake", mailbox.hasStaged(storeID))
        tearDown()
        setUp()
        assertEquals(Mailbox.Outcome.Staged, mailbox.refresh(target, unlocked = false, now))
        serve("off", etag = "\"2\"")
        assertEquals(Mailbox.Outcome.Off, mailbox.refresh(target, unlocked = false, now))
        assertFalse("fetched", mailbox.hasStaged(storeID))
    }

    /** What was staged for a store no app uses goes with the sweep of copies. */
    @Test
    fun testStagedCopiesOfStoresGoneAreSwept() = runTest {
        assertEquals(Mailbox.Outcome.Staged, mailbox.refresh(target, unlocked = false, now))
        mailbox.sweepStaged(setOf(storeID))
        assertTrue(mailbox.hasStaged(storeID))
        mailbox.sweepStaged(emptySet())
        assertFalse(mailbox.hasStaged(storeID))
    }

    /** A locked wake asks with the staged manifest's ETag, and a staging cut short keeps the bodies it brought for the next try. */
    @Test
    fun testStagedBodiesAndETagOutlastATry() = runTest {
        assertEquals(Mailbox.Outcome.Staged, mailbox.refresh(target, unlocked = false, now))
        relayStub.answers["/v1/box/m/${target.slot}"] = FetchResponse(304)
        assertEquals(Mailbox.Outcome.Unchanged, mailbox.refresh(target, unlocked = false, now))
        assertEquals("\"1\"", relayStub.seen.last().header("If-None-Match"))
        serve("copy", etag = "\"2\"")
        relayStub.answers.remove("/v1/box/c/${MailboxVectors.CHUNK}")
        assertEquals("its body wasn't fetched again", Mailbox.Outcome.Staged, mailbox.refresh(target, unlocked = false, now))
        relayStub.answers.clear()
        assertEquals(Mailbox.Outcome.Updated, mailbox.finishStaged(target, now))
        assertEquals(MailboxVectors.bodyPlain, bodyText())
    }

    /** The copy kept is whichever of the direct and mailbox copies was made later. */
    @Test
    fun testAnOlderCopyDoesntReplaceANewerOne() = runTest {
        commitDirect(made = "2026-10-24T08:00:00Z", into = storeID)
        assertEquals(Mailbox.Outcome.Unchanged, mailbox.refresh(target, unlocked = true, now))
        assertEquals(AdminAPI.parseDate("2026-10-24T08:00:00Z"), store.copy(storeID, now)?.manifest?.made)
    }

    /**
     * After a move, a copy from the computer for the phone's new person replaces the one here
     * though made before it: the connector may hand on the copy another of that person's phones
     * brought first. So does the same person's older one, the computer's current build.
     */
    @Test
    fun testACopyForAnotherPersonReplacesANewerOne() = runTest {
        assertEquals(CopyFetcher.Outcome.Updated, commitDirect(made = "2026-10-24T08:00:00Z", into = storeID, person = "guest:p-annie"))
        assertEquals(CopyFetcher.Outcome.Updated, commitDirect(made = "2026-10-24T07:00:00Z", into = storeID, person = "guest:p-annie"))
        assertEquals(CopyFetcher.Outcome.Updated, commitDirect(made = "2026-10-24T06:00:00Z", into = storeID))
        assertEquals(MailboxVectors.person, store.stamp(storeID, now)?.person)
        assertEquals(MailboxVectors.person, store.person(storeID))
    }

    /**
     * After a look takes this phone for someone else and drops the copy built for the person
     * before, none of theirs comes in, though the relay still holds the one this phone took and,
     * with the copy gone, neither its ETag nor its seq stops it: not from the mailbox, after a
     * relaunch too, nor any commit. A look that takes the phone for them again lets theirs in.
     */
    @Test
    fun testADroppedPersonsCopiesStayOut() = runTest {
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        look("guest:p-annie")
        mailbox.refresh(target, unlocked = true, now)
        assertFalse("the mailbox brought the copy back", store.exists(storeID))
        relaunch()
        mailbox.refresh(target, unlocked = true, now)
        assertFalse("the mailbox brought the copy back after a relaunch", store.exists(storeID))
        store.writeBody(MailboxVectors.bodyPlain.toByteArray(), MailboxVectors.bodySHA256, storeID)
        assertThrows("a commit brought it back", IllegalArgumentException::class.java) { store.commit(MailboxVectors.plain("copy"), now, storeID) }
        look(MailboxVectors.person)
        assertEquals("taken for them again, the phone kept theirs out", Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
    }

    /**
     * A move by mistake and back while the computer can't be reached: the look that took this
     * phone for Annie dropped Sam's copy and brought hers. The relay can then serve Sam's copy
     * made before that look, until the connector's next round replaces it, or his next one, made
     * after the move back. Nothing tells them apart without the computer's clock, so neither
     * comes in, and Annie's goes too, lest it show to Sam. His comes in once a look takes the
     * phone for him again.
     */
    @Test
    fun testADroppedPersonsCopyComesInAtTheNextLook() = runTest {
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        look("guest:p-annie")
        commitDirect(made = "2026-10-23T19:00:00Z", into = storeID, person = "guest:p-annie")
        serveCopy(made = "2026-10-23T18:45:00Z", seq = 1761244200001, etag = "\"2\"")
        assertEquals(Mailbox.Outcome.Refused, mailbox.refresh(target, unlocked = true, now))
        assertFalse("Sam's copy from before the move came in, or Annie's stayed", store.exists(storeID))
        commitDirect(made = "2026-10-23T19:10:00Z", into = storeID, person = "guest:p-annie")
        serveCopy(made = "2026-10-23T19:30:00Z", seq = 1761244200002, etag = "\"3\"")
        assertEquals(Mailbox.Outcome.Refused, mailbox.refresh(target, unlocked = true, now))
        assertFalse("Sam's copy from after the move back came in, or Annie's stayed", store.exists(storeID))
        look(MailboxVectors.person)
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        assertEquals(MailboxVectors.person, store.stamp(storeID, now)?.person)
    }

    /**
     * A move the mailbox finds first, as while Ovenlight is away: the look before took the phone
     * for Sam, and the mailbox brings Annie's copy. Neither stays, across a relaunch too, until a
     * look takes the phone for her: then hers comes in.
     */
    @Test
    fun testAMoveTheMailboxFindsFirstWaitsForALook() = runTest {
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        serveCopy(made = "2026-10-23T19:00:00Z", seq = 1761244200001, etag = "\"2\"", person = "guest:p-annie")
        assertEquals(Mailbox.Outcome.Refused, mailbox.refresh(target, unlocked = true, now))
        assertFalse("Sam's copy stayed", store.exists(storeID))
        relaunch()
        assertEquals(Mailbox.Outcome.Refused, mailbox.refresh(target, unlocked = true, now))
        assertNull("Annie's copy came in before a look took the phone for her", store.copy(storeID, now))
        look("guest:p-annie")
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        assertEquals("guest:p-annie", store.copy(storeID, now)?.manifest?.person)
    }

    /**
     * The computer's 404 `not_found` deletes the copy, and whom the computer takes this phone for
     * stays: the relay's copy of the person before still doesn't come in.
     */
    @Test
    fun testANotFoundKeepsWhomTheComputerTookThePhoneFor() = runTest {
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        look("guest:p-annie")
        commitDirect(made = "2026-10-23T19:00:00Z", into = storeID, person = "guest:p-annie")
        relayStub.answers["/__ovenlight/copy"] = FetchResponse(404, """{"code":"not_found","error":"no copy"}""".toByteArray())
        assertEquals(CopyFetcher.Outcome.Removed, CopyFetcher.refresh(host, "/", storeID, relayStub.send, store, now))
        assertEquals("guest:p-annie", store.person(storeID))
        assertEquals(Mailbox.Outcome.Refused, mailbox.refresh(target, unlocked = true, now))
        assertFalse("Sam's copy came back after the 404", store.exists(storeID))
    }

    /**
     * Any order of what this phone hears of whom it is (looks, copies from the computer and its
     * 404s, mailbox copies and `off`s, relaunches) through moves and moves back keeps the person's
     * promises after every step: only the person the computer last named, or with none yet the
     * first copy's, has a copy here ([CopyStore.person]), which a relaunch or a removal keeps; a
     * mailbox copy for them is never refused, and one for anyone else not yet taken leaves no copy
     * here.
     */
    @Test
    fun testAnyOrderOfWhatThePhoneHearsKeepsItsPerson() = runTest {
        val people = listOf(MailboxVectors.person, "guest:p-annie")
        for (seed in 1L..3L) {
            tearDown()
            setUp()
            val random = Random(seed)
            var who = people[0]
            var expected: String? = null
            var clock = AdminAPI.parseDate("2026-10-23T18:30:00Z")!!
            // The relay's object for this phone: the vectors' copy, Sam's, until a round.
            var slotPerson: String? = people[0]
            var slotSeq = 1761244200000
            var taken = 0L
            for (step in 0 until 150) {
                clock = clock.plusSeconds(60)
                val context = "seed $seed, step $step"
                when (random.nextInt(7)) {
                    0 -> who = people[1 - people.indexOf(who)]
                    1 -> {
                        // The connector's round: the off record or the person's copy, under a higher seq.
                        slotPerson = if (random.nextBoolean()) null else who
                        slotSeq++
                        val person = slotPerson
                        if (person != null) serveCopy(clock.toString(), slotSeq, "\"$slotSeq\"", person) else serveOff(clock.toString(), slotSeq)
                    }
                    2 -> {
                        look(who)
                        expected = who
                    }
                    3 -> {
                        assertEquals(context, CopyFetcher.Outcome.Updated, commitDirect(clock.toString(), storeID, clock, who))
                        expected = who
                    }
                    4 -> {
                        relayStub.answers["/__ovenlight/copy"] = FetchResponse(404, """{"code":"not_found"}""".toByteArray())
                        CopyFetcher.refresh(host, "/", storeID, relayStub.send, store, clock)
                        assertFalse(context, store.exists(storeID))
                    }
                    5 -> {
                        val record = expected
                        val outcome = mailbox.refresh(target, unlocked = true, clock)
                        if (outcome in setOf(Mailbox.Outcome.Updated, Mailbox.Outcome.Off, Mailbox.Outcome.Unchanged)) taken = slotSeq
                        if (outcome == Mailbox.Outcome.Updated && record == null) expected = slotPerson
                        if (slotPerson != null && (record == null || slotPerson == record)) {
                            assertFalse("$context: a copy for the phone's person was refused", outcome == Mailbox.Outcome.Refused)
                        } else if (slotPerson != null && slotSeq > taken) {
                            assertEquals(context, Mailbox.Outcome.Refused, outcome)
                            assertFalse("$context: a copy stayed though the mailbox brought another person's", store.exists(storeID))
                        }
                    }
                    else -> relaunch()
                }
                assertEquals("$context: the phone's person", expected, store.person(storeID))
                store.stamp(storeID, clock)?.let { assertEquals("$context: a copy here for someone else", expected, it.person) }
                store.copy(storeID, clock)?.let { assertEquals("$context: a copy opens for someone else", expected, it.manifest.person) }
            }
        }
    }

    /**
     * A look whose whoami takes this phone for [person], in front, so after the stamps' read, up
     * to where it drops a copy built for anyone else (KeepWarmSession.dropCopy).
     */
    private fun look(person: String) {
        store.warm(now)
        store.see(person, storeID)
        if (store.stamp(storeID, now)?.let { it.person != person } == true) store.remove(storeID)
    }

    /** Ovenlight starting again: the store and the mailbox read what's on disk. */
    private fun relaunch() {
        store = CopyStore(store.root, seal)
        mailbox = Mailbox(relay, relayStub.send, store, MailboxLedger(File(root, "mailbox.json")), File(root, "staged"), sealing)
    }

    /** Serves the vectors' copy as its computer would make it at [made], under [seq], sealed to this phone's key, built for [person]. */
    private fun serveCopy(made: String, seq: Long, etag: String, person: String = MailboxVectors.person) {
        relayStub.answers["/v1/box/m/${target.slot}"] = FetchResponse(200, sealing.seal(remade("copy", made, seq, person), key), mapOf("ETag" to etag))
    }

    /** Serves an `off` record made at [made], under [seq], sealed to this phone's key. */
    private fun serveOff(made: String, seq: Long) {
        relayStub.answers["/v1/box/m/${target.slot}"] = FetchResponse(200, sealing.seal(remade("off", made, seq), key), mapOf("ETag" to "\"$seq\""))
    }

    /**
     * Android only: the phone locks as the mailbox's copy comes, after the check that it was
     * unlocked, so the copy here, made later, can't be opened. Whose copies come in is the
     * record's ([CopyStore.person]), which isn't sealed: the mailbox's older copy for the same
     * person stays out with nothing opened, and once the phone is unlocked the copy here counts
     * again, for its tile and the next look.
     */
    @Test
    fun testACopyHereNotReadableYetLeavesTheMailboxCopyForLater() = runTest {
        commitDirect(made = "2026-10-24T08:00:00Z", into = storeID)
        // As a wake before Ovenlight has come to the front, whose store has read no stamps.
        relaunch()
        seal.refusing = true
        assertEquals(Mailbox.Outcome.Unchanged, mailbox.refresh(target, unlocked = true, now))
        seal.refusing = false
        store.warm(now)
        assertEquals("the copy here counted as none", MailboxVectors.person, store.stamp(storeID, now)?.person)
        assertEquals(AdminAPI.parseDate("2026-10-24T08:00:00Z"), store.copy(storeID, now)?.manifest?.made)
    }

    /** A revocation made before the copy here, as a relay could replay to a guest invited again whose copies since came direct, is refused by fetch and by wake. */
    @Test
    fun testARevocationOlderThanTheCopyHereIsRefused() = runTest {
        commitDirect(made = "2026-10-24T08:00:00Z", into = storeID)
        serve("removed")
        assertEquals(Mailbox.Outcome.Refused, mailbox.refresh(target, unlocked = true, now))
        assertEquals(Mailbox.Outcome.Refused, mailbox.revoke(sealing.seal(MailboxVectors.plain("removed"), key), target, now))
        assertEquals(MailboxVectors.bodyPlain, bodyText())
    }

    /**
     * A copy made while its computer's clock ran ahead counts as made when it came, as no copy is
     * made later: once the clock is set right, a copy made since replaces it, direct or from the
     * mailbox, and one made before it came still doesn't.
     */
    @Test
    fun testACopyFromAheadOfThePhonesClockHoldsBackNoLaterCopy() = runTest {
        commitDirect(made = "2026-10-25T08:00:00Z", into = storeID)
        assertEquals("the mailbox's, made before it came", Mailbox.Outcome.Unchanged, mailbox.refresh(target, unlocked = true, now))
        val later = now.plusSeconds(2 * 3600)
        relayStub.answers["/v1/box/m/${target.slot}"] =
            FetchResponse(200, sealing.seal(remade("copy", "2026-10-24T09:00:00Z", seq = 1761244200001), key), mapOf("ETag" to "\"2\""))
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, later))
        assertEquals(AdminAPI.parseDate("2026-10-24T09:00:00Z"), store.copy(storeID, later)?.manifest?.made)
        commitDirect(made = "2026-10-24T09:30:00Z", into = storeID, at = later)
        assertEquals(AdminAPI.parseDate("2026-10-24T09:30:00Z"), store.copy(storeID, later)?.manifest?.made)
    }

    /** A revocation made after a copy from ahead of the phone's clock came is taken, and one made before it came still isn't. */
    @Test
    fun testARevocationAfterACopyFromAheadOfThePhonesClockApplies() = runTest {
        commitDirect(made = "2026-10-25T08:00:00Z", into = storeID)
        val later = now.plusSeconds(3600)
        assertEquals(Mailbox.Outcome.Refused, mailbox.revoke(sealing.seal(MailboxVectors.plain("removed"), key), target, later))
        assertEquals(MailboxVectors.bodyPlain, bodyText())
        assertEquals(Mailbox.Outcome.Removed, mailbox.revoke(sealing.seal(remade("removed", "2026-10-24T08:30:00Z"), key), target, later))
        assertNull(store.copy(storeID, later))
    }

    /**
     * Android only: a revocation needs no Keystore key, as a locked phone's copies refuse it from
     * Android 15: the copy's `made`, the ledger and what was staged are plain files, and wiping
     * only deletes.
     */
    @Test
    fun testARevocationNeedsNoKeystoreKey() = runTest {
        commitDirect(made = "2026-10-23T18:00:00Z", into = storeID)
        seal.refusing = true
        assertEquals(Mailbox.Outcome.Staged, mailbox.refresh(target, unlocked = false, now))
        assertEquals(Mailbox.Outcome.Removed, mailbox.revoke(sealing.seal(MailboxVectors.plain("removed"), key), target, now))
        assertFalse("the copy", store.exists(storeID) || store.directory(storeID).exists())
        assertFalse("and what was staged", mailbox.hasStaged(storeID))
    }

    @Test
    fun testRedirectsStayOnTheRelayOverHTTPS() {
        val relay = "https://relay.test/".toHttpUrl()
        assertTrue(PilotLightRelay.follows("https://relay.test/v1/box/m/x".toHttpUrl(), relay))
        assertFalse("plain http", PilotLightRelay.follows("http://relay.test/v1/box/m/x".toHttpUrl(), relay))
        assertFalse(PilotLightRelay.follows("https://elsewhere.test/v1/box/m/x".toHttpUrl(), relay))
        assertFalse(PilotLightRelay.follows("https://relay.test:8443/v1/box/m/x".toHttpUrl(), relay))
    }

    /** No copy can set a cookie, however it came: only the headers the connector copies stay. */
    @Test
    fun testHeadersOutsideTheCopiedOnesAreDropped() {
        val headers = mapOf("Content-Type" to "text/html", "Set-Cookie" to "session=1", "X-Other" to "1", "Content-Security-Policy" to "default-src 'self'")
        val manifest = manifest(listOf(Answer("/", headers = headers, body = "x")))
        assertEquals(listOf("Content-Security-Policy", "Content-Type"), CopyManifest.decode(manifest)?.entries?.single()?.headers?.keys?.sorted())
    }

    /**
     * The starter's name and key come from the link's auth key, and only the connector's signing
     * key, as the link gives it, opens a starter: anyone with the link could seal one. The core
     * does this, and android/core's TestOpensTheMailboxVectors holds it to these vectors; here
     * the JVM's stand-in for it does, so the tests that open a starter through it open what the
     * core would.
     */
    @Test
    fun testAStarterOpensOnlyWithTheConnectorsSignature() {
        val keyHash = MessageDigest.getInstance("SHA-256").digest(MailboxVectors.starter("authKey").toByteArray())
        assertEquals(MailboxVectors.starter("keyHash"), keyHash.joinToString("") { "%02x".format(it) })
        val starterHost = MailboxVectors.starter("host").uppercase()
        assertEquals(MailboxVectors.starter("name"), sealing.starterName(keyHash, starterHost))
        val starterKey = sealing.starterKey(keyHash, starterHost)
        assertEquals(MailboxVectors.starter("key"), Base64.getEncoder().encodeToString(starterKey))
        val signer = Base64.getUrlDecoder().decode(MailboxVectors.starter("signingKey"))
        val plain = sealing.openStarter(starterKey, signer, Base64.getDecoder().decode(MailboxVectors.starter("object")))
        assertEquals(MailboxVectors.starter("plain"), plain.decodeToString())
        assertEquals(Instant.parse("2026-10-30T19:30:00Z"), MailboxManifest.decode(plain)?.expires)
        assertEquals(MailboxVectors.starter("invite"), MailboxManifest.decode(plain)?.invite)
        assertThrows("a forged starter", Exception::class.java) {
            sealing.openStarter(starterKey, signer, Base64.getDecoder().decode(MailboxVectors.starter("forged")))
        }
        assertThrows("another connector's key", Exception::class.java) {
            sealing.openStarter(starterKey, ByteArray(32).also(SecureRandom()::nextBytes), Base64.getDecoder().decode(MailboxVectors.starter("object")))
        }
    }

    /** The invite link carries the signing key. One that isn't a key costs only the starter. */
    @Test
    fun testTheInviteLinkCarriesTheSigningKey() {
        val signing = MailboxVectors.starter("signingKey")
        val link = "ovenlight://join?control=https%3A%2F%2Fcontrolplane.tailscale.com&key=tskey-1&owner=Riley&app=chores&invite=i1&host=$host&name=Chores&to=Sam"
        assertEquals(signing, InviteLink.parse(URI("$link&sign=$signing&v=1"), allowLocalHTTP = false).sign)
        assertNull(InviteLink.parse(URI("$link&v=1"), allowLocalHTTP = false).sign)
        assertNull(InviteLink.parse(URI("$link&sign=short&v=1"), allowLocalHTTP = false).sign)
    }

    /** An invite's starter copy opens in a store of its own, only when the link's key signed it. */
    @Test
    fun testOpensAStarterOnlyWhenSigned() = runTest {
        val invite = InviteLink(
            control = URI("https://controlplane.tailscale.com"), key = MailboxVectors.starter("authKey"), owner = "Riley", app = "chores",
            invite = MailboxVectors.starter("invite"), host = host, name = "Chores", to = "Sam", sign = MailboxVectors.starter("signingKey"),
        )
        fun claim(invite: InviteLink, registered: Boolean? = true) = PendingClaim(invite, now, registered)
        val path = "/v1/box/s/${MailboxVectors.starter("name")}"
        relayStub.answers[path] = FetchResponse(200, Base64.getDecoder().decode(MailboxVectors.starter("forged")))
        assertNull(mailbox.openStarter(claim(invite), now))
        relayStub.answers[path] = FetchResponse(200, Base64.getDecoder().decode(MailboxVectors.starter("object")))
        assertNull("a link whose key didn't register the node, for a network already joined", mailbox.openStarter(claim(invite, registered = null), now))
        val opened = mailbox.openStarter(claim(invite), now)!!
        assertEquals(Instant.parse("2026-10-30T19:30:00Z"), opened.expires)
        assertEquals(listOf("/"), store.copy(opened.storeID, now)?.manifest?.entries?.map { it.path })
        assertFalse("due at once, so the first live load brings the guest's own", KeepWarmSession.recent(store.stamp(opened.storeID, now)!!.fetched, now))
        assertNull("past its expiry", mailbox.openStarter(claim(invite), opened.expires.plusSeconds(1)))
        assertNull("a link without a signing key", mailbox.openStarter(claim(invite.copy(sign = null)), now))
        val second = invite.copy(key = MailboxVectors.starter("authKey2"), invite = MailboxVectors.starter("invite2"))
        val secondHash = MessageDigest.getInstance("SHA-256").digest(second.key.toByteArray())
        relayStub.answers["/v1/box/s/${sealing.starterName(secondHash, host)}"] = FetchResponse(200, Base64.getDecoder().decode(MailboxVectors.starter("resealed")))
        assertNull("another invite's starter, sealed again under this one's key", mailbox.openStarter(claim(second), now))
    }

    /**
     * A starter opens only for the invite it names: one sealed again under another invite's key
     * checks with the signing key, but isn't that invite's.
     */
    @Test
    fun testAStarterIsOnlyTheInviteItNames() {
        fun link(id: String, key: String, host: String = MailboxVectors.starter("host")) = InviteLink(
            control = URI("https://controlplane.tailscale.com"), key = key, owner = "Riley", app = "chores",
            invite = id, host = host, name = "Chores", to = "Sam", sign = MailboxVectors.starter("signingKey"),
        )
        val keyHash = MessageDigest.getInstance("SHA-256").digest(MailboxVectors.starter("authKey2").toByteArray())
        val key = sealing.starterKey(keyHash, MailboxVectors.starter("host"))
        assertEquals(MailboxVectors.starter("key2"), Base64.getEncoder().encodeToString(key))
        val signer = Base64.getUrlDecoder().decode(MailboxVectors.starter("signingKey"))
        val resealed = MailboxManifest.decode(sealing.openStarter(key, signer, Base64.getDecoder().decode(MailboxVectors.starter("resealed"))))!!
        assertFalse(Mailbox.isStarter(resealed, link(MailboxVectors.starter("invite2"), MailboxVectors.starter("authKey2"))))
        assertTrue(Mailbox.isStarter(resealed, link(MailboxVectors.starter("invite"), MailboxVectors.starter("authKey"))))
        assertFalse(Mailbox.isStarter(resealed, link(MailboxVectors.starter("invite"), MailboxVectors.starter("authKey"), host = "notes.tailabc123.ts.net")))
        val unnamed = JsonObject(Json.parseToJsonElement(MailboxVectors.starter("plain")).jsonObject - "invite").toString().toByteArray()
        assertFalse("one naming no invite", Mailbox.isStarter(MailboxManifest.decode(unnamed)!!, link(MailboxVectors.starter("invite"), MailboxVectors.starter("authKey"))))
    }

    /**
     * A starter ages from when its computer made it, as a mailbox copy does, so a relay serving an
     * old one can't stretch it past a copy's age: one too old to show is no starter. One that opens
     * is due for a fresh copy at once.
     */
    @Test
    fun testAStarterAgesFromWhenItWasMade() = runTest {
        val keyHash = MessageDigest.getInstance("SHA-256").digest(MailboxVectors.starter("authKey").toByteArray())
        val key = sealing.starterKey(keyHash, host)
        val plain = sealing.openStarter(key, Base64.getUrlDecoder().decode(MailboxVectors.starter("signingKey")), Base64.getDecoder().decode(MailboxVectors.starter("object")))
        val signer = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val sign = Base64.getUrlEncoder().withoutPadding().encodeToString(signer.public.encoded.takeLast(32).toByteArray())
        val invite = InviteLink(
            control = URI("https://controlplane.tailscale.com"), key = MailboxVectors.starter("authKey"), owner = "Riley", app = "chores",
            invite = MailboxVectors.starter("invite"), host = host, name = "Chores", to = "Sam", sign = sign,
        )
        relayStub.answers["/v1/box/c/${MailboxVectors.CHUNK}"] = FetchResponse(200, MailboxVectors.bodySealed)
        suspend fun open(made: Instant): Mailbox.Starter? {
            val remade = JsonObject(Json.parseToJsonElement(plain.decodeToString()).jsonObject + ("made" to JsonPrimitive(made.toString()))).toString().toByteArray()
            val signed = Signature.getInstance("Ed25519").apply { initSign(signer.private); update(remade) }.sign() + remade
            val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
            val sealed = nonce + Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce)) }.doFinal(signed)
            relayStub.answers["/v1/box/s/${sealing.starterName(keyHash, host)}"] = FetchResponse(200, sealed)
            return mailbox.openStarter(PendingClaim(invite, now, true), now)
        }
        val copies = File(root, "copies").walk().count()
        assertNull("made 31 days ago", open(now.minus(java.time.Duration.ofDays(31))))
        assertEquals("and leaves no copy", copies, File(root, "copies").walk().count())
        val fresh = open(now)!!
        assertNotNull(store.copy(fresh.storeID, now))
        assertFalse("due at once", KeepWarmSession.recent(store.stamp(fresh.storeID, now)!!.fetched, now))
    }

    /** A claim says how long it waited for the computer: from a minute up, at most 8 days. */
    @Test
    fun testAClaimSaysHowLongItWaited() {
        val now = Instant.ofEpochSecond(1_800_000_000)
        assertNull(Claim.waited(now.minusSeconds(59), now))
        assertEquals(600L, Claim.waited(now.minusSeconds(600), now))
        assertEquals(8L * 24 * 3600, Claim.waited(now.minusSeconds(30L * 24 * 3600), now))
        assertNull("a clock set back", Claim.waited(now.plusSeconds(600), now))
        val invite = InviteLink(control = URI("https://c.example"), key = "tskey-1", owner = "R", app = "a", invite = "i", host = host, name = "E", to = "")
        val body = okio.Buffer().also { Claim.request(invite, host, waited = 600).body!!.writeTo(it) }.readUtf8()
        assertEquals(JsonObject(mapOf("key" to JsonPrimitive("tskey-1"), "waited" to JsonPrimitive(600))), Json.parseToJsonElement(body))
    }

    /** Missing and old copies ride with the next registration, and a 200 clears what it took. */
    @Test
    fun testMissesRideWithTheRegistration() {
        val misses = CopyMisses(MemoryStore())
        assertNull(misses.counts(host))
        misses.note(CopyMisses.Kind.None, host)
        misses.note(CopyMisses.Kind.None, host.uppercase())
        misses.note(CopyMisses.Kind.Old, host)
        val counts = misses.counts(host)!!
        assertEquals(CopyMisses.Counts(none = 2, old = 1), counts)
        val fields = Json.parseToJsonElement(PushRegistration.body(PushRegistration.body("k", null, alerts = true, sleep = true), counts)).jsonObject
        assertEquals(JsonObject(mapOf("none" to JsonPrimitive(2), "old" to JsonPrimitive(1))), fields["misses"])
        assertEquals(JsonPrimitive("k"), fields["key"])
        misses.note(CopyMisses.Kind.Old, host) // while the registration was on its way
        misses.clear(counts, host)
        assertEquals(CopyMisses.Counts(none = 0, old = 1), misses.counts(host))
        misses.clear(CopyMisses.Counts(none = 0, old = 1), host)
        assertNull(misses.counts(host))
    }

    /** A copy brought from the computer (CopyFetcher), made at [made], which came at [at], built for [person]. */
    private suspend fun commitDirect(made: String, into: UUID, at: Instant = now, person: String = MailboxVectors.person): CopyFetcher.Outcome {
        val body = MailboxVectors.bodyPlain
        relayStub.answers["/__ovenlight/copy"] = FetchResponse(200, manifest(listOf(Answer("/", body = body)), made = made, person = person))
        relayStub.answers["/__ovenlight/copy/${MailboxVectors.bodySHA256}"] = FetchResponse(200, body.toByteArray())
        return CopyFetcher.refresh(host, "/", into, relayStub.send, store, at)
    }

    /** The vectors' [kind] manifest as its computer would make it at [made], with [seq] if given, and a copy built for [person] if given. */
    private fun remade(kind: String, made: String, seq: Long? = null, person: String? = null): ByteArray {
        val plain = Json.parseToJsonElement(MailboxVectors.plain(kind).decodeToString()).jsonObject
        val whoami = person?.let { mapOf("whoami" to JsonObject(plain.getValue("whoami").jsonObject + ("userId" to JsonPrimitive(it)))) } ?: emptyMap()
        return JsonObject(plain + ("made" to JsonPrimitive(made)) + (seq?.let { mapOf("seq" to JsonPrimitive(it)) } ?: emptyMap()) + whoami).toString().toByteArray()
    }
}
