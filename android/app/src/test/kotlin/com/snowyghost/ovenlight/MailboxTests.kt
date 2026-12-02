package com.snowyghost.ovenlight

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.math.BigInteger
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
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
import org.junit.Assert.assertNotEquals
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

    /** One of the padded vectors' fields, plain or sealed, of the copy or the starter, padded past a KiB as the connector sends them. */
    fun padded(kind: String, field: String): String = json.getValue("padded").jsonObject.getValue(kind).jsonObject.getValue(field).jsonPrimitive.content
}

private const val host = "chores.tailabc123.ts.net"
private const val relay = "https://relay.test/"

/** The relay, as each path answers. Reads past a request's cap are no answer, as TailnetCore's. */
private class StubRelay {
    val answers = mutableMapOf<String, FetchResponse>()
    val seen = mutableListOf<Request>()

    /** Runs as each request comes, before it's answered. */
    var onRequest: ((Request) -> Unit)? = null

    val send: Send = { request ->
        seen += request
        onRequest?.invoke(request)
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
        var locked = false

        override val isLocked: Boolean get() = locked

        /** Runs as a commit seals the copy's own file, past its fetch's last check for cancellation. */
        @Volatile var committing: (() -> Unit)? = null

        override fun seal(plain: ByteArray, name: String): ByteArray {
            if (refusing) throw GeneralSecurityException()
            if (name.endsWith("/copy.json")) committing?.invoke()
            return super.seal(plain, name)
        }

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

    /** A ledger that reads but doesn't decode starts over, rather than leaving the mailbox shut for good. */
    @Test
    fun testAnUndecodableLedgerStartsOver() = runTest {
        File(root, "mailbox.json").writeText("{not json")
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        assertEquals(MailboxVectors.bodyPlain, bodyText())
    }

    /** The records for push keys that are gone go at the launch sweep, the ones still kept stay. */
    @Test
    fun testTheLedgerKeepsOnlyTheSlotsOfKeysStillHere() = runTest {
        val ledger = MailboxLedger(File(root, "sweep.json"))
        ledger.set(MailboxLedger.Record(3), "kept")
        ledger.set(MailboxLedger.Record(5), "gone")
        ledger.keep(setOf("kept"))
        assertEquals(setOf("kept"), MailboxLedger(File(root, "sweep.json")).read()?.keys)

        val keys = PushKeys(File(root, "push-keys.json"), KeySeal.random(), sealing)
        val key = keys.key(host, owner = true, create = true)!!
        assertEquals(setOf(sealing.slotName(sealing.publicKey(key))), keys.slots())
    }

    /**
     * Android only: a key broken for good, as one sealed under a Keystore key since replaced,
     * opens nothing sent to it here, so its slot leaves with those of keys that are gone, and
     * so do their records. A key that won't open just now keeps every record.
     */
    @Test
    fun testABrokenKeysSlotLeavesTheLedger() {
        val file = File(root, "push-keys.json")
        val broken = PushKeys(file, KeySeal.random(), sealing).key("broken.example.ts.net", owner = true, create = true)!!
        val keys = PushKeys(file, seal, sealing)
        val kept = sealing.slotName(sealing.publicKey(keys.key(host, owner = true, create = true)!!))
        val ledger = MailboxLedger(File(root, "sweep.json"))
        for (slot in listOf(kept, sealing.slotName(sealing.publicKey(broken)), "gone")) ledger.set(MailboxLedger.Record(3), slot)

        seal.refusing = true
        // As the launch sweep does.
        keys.slots()?.let(ledger::keep)
        assertEquals("a refusal that may pass", 3, MailboxLedger(File(root, "sweep.json")).read()?.size)
        seal.refusing = false
        keys.slots()?.let(ledger::keep)
        assertEquals(setOf(kept), MailboxLedger(File(root, "sweep.json")).read()?.keys)
    }

    /** A keys file that can't be read is no word of which keys are gone, so the launch sweep drops no record. */
    @Test
    fun testAKeychainReadThatFailsKeepsTheLedger() {
        val file = File(root, "push-keys.json")
        val keys = PushKeys(file, seal, sealing)
        val slot = sealing.slotName(sealing.publicKey(keys.key(host, owner = true, create = true)!!))
        val ledger = MailboxLedger(File(root, "sweep.json"))
        for (each in listOf(slot, "gone")) ledger.set(MailboxLedger.Record(3), each)
        // A folder in the file's place reads as an IOException.
        assertTrue(file.delete() && file.mkdir())
        assertNull(keys.slots())
        keys.slots()?.let(ledger::keep)
        assertEquals(setOf(slot, "gone"), MailboxLedger(File(root, "sweep.json")).read()?.keys)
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

    /** A copy made in a year no calendar holds is no copy, rather than an age that overflows. */
    @Test
    fun testACopyMadeBeyondYear9999IsNotTaken() = runTest {
        val manifest = Json.parseToJsonElement(MailboxVectors.plain("copy").decodeToString()).jsonObject
        val far = JsonObject(manifest + ("made" to JsonPrimitive("+999999999-12-31T23:59:59Z"))).toString()
        relayStub.answers["/v1/box/m/${target.slot}"] = FetchResponse(200, sealing.seal(far.toByteArray(), key), mapOf("ETag" to "\"1\""))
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

    /**
     * A `removed` taken but not acted on, as when Ovenlight was killed after saving the ledger and
     * before ending access, answers `removed` again at the next fetch, so access ends then
     * ([MailboxRefresh.handle], for an app still shared here), and the ask isn't one its ETag
     * would have the relay answer 304. An `off` taken stays taken.
     */
    @Test
    fun testARemovedTakenBeforeAKillEndsAccessAtTheNextFetch() = runTest {
        serve("removed", etag = "\"2\"")
        assertEquals(Mailbox.Outcome.Removed, mailbox.refresh(target, unlocked = true, now))
        relayStub.seen.clear()
        assertEquals("the next fetch left the app shared", Mailbox.Outcome.Removed, mailbox.refresh(target, unlocked = true, now))
        assertNull("the relay would answer a conditional ask 304", relayStub.seen.last().header("If-None-Match"))
        assertEquals(
            "a wake's record left the app shared", Mailbox.Outcome.Removed,
            mailbox.revoke(sealing.seal(MailboxVectors.plain("removed"), key), target, now),
        )

        tearDown()
        setUp()
        serve("off", etag = "\"2\"")
        assertEquals(Mailbox.Outcome.Off, mailbox.refresh(target, unlocked = true, now))
        assertEquals(Mailbox.Outcome.Unchanged, mailbox.refresh(target, unlocked = true, now))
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

    /** A manifest that names another app's host is refused and changes nothing here, though it opens with this app's key. */
    @Test
    fun testAManifestForAnotherHostIsRefused() = runTest {
        val elsewhere = Mailbox.Target("notes.tailabc123.ts.net", storeID, "/", key, target.slot)
        assertEquals(Mailbox.Outcome.Failed, mailbox.refresh(elsewhere, unlocked = true, now))
        assertNull(store.copy(storeID, now))
        assertEquals("the refused copy was written to the ledger", Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        assertEquals(Mailbox.Outcome.Failed, mailbox.revoke(sealing.seal(MailboxVectors.plain("removed"), key), elsewhere, now))
        assertNotNull(store.copy(storeID, now))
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
     * a fetched one does, `off` takes only the copy, by its `seq` whenever it was made, and one
     * sealed to a key this phone doesn't hold does nothing. The registry's removal takes the app's
     * key with it (testARemovedAppsKeyGoesUnlessAnotherAppKeepsIt).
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
                    "made" to JsonPrimitive(made), "whoami" to JsonObject(mapOf("userId" to JsonPrimitive(MailboxVectors.person))), "entries" to JsonArray(emptyList()),
                ),
            ).toString().toByteArray(),
            to,
        )
        assertNull("a key this phone doesn't hold", refresh.revoke(record("removed", 1, to = sealing.newPushKey())))
        assertEquals(Mailbox.Outcome.Off, refresh.revoke(record("off", 1)))
        assertEquals("off takes only the copy", emptyList<WebApp>(), ended)
        commitDirect(made = "2026-10-23T18:40:00Z", into = app.dataStoreID)
        assertEquals(Mailbox.Outcome.Off, refresh.revoke(record("off", 2, made = "2026-10-23T18:35:00Z")))
        assertNull("an off made before the copy", store.copy(app.dataStoreID, now))
        commitDirect(made = "2026-10-23T18:40:00Z", into = app.dataStoreID)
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
                    "made" to JsonPrimitive("2026-10-23T18:45:00Z"), "whoami" to JsonObject(mapOf("userId" to JsonPrimitive(MailboxVectors.person))), "entries" to JsonArray(emptyList()),
                ),
            ).toString().toByteArray(),
            key,
        )
        val notices = FakeNotices()
        val delivery = PushDelivery({ keys.all() }, sealing, notices, PushSeen(MemoryStore()), { true }) { it?.let { record -> refresh.revoke(record) } }
        commitDirect(made = "2026-10-23T18:40:00Z", into = app.dataStoreID)
        assertNotNull(store.copy(app.dataStoreID, now))
        delivery.receive(mapOf("w" to "1", "r" to Base64.getEncoder().encodeToString(record)), now)
        assertNull("the copy is gone", store.copy(app.dataStoreID, now))
        assertEquals("and nothing shows", emptyList<FakeNotices.Posted>(), notices.posted)
    }

    /** A wake's work says whether it finished in its time, so what's left goes to a job (see BackgroundJobs). */
    @Test
    fun testAWakesWorkSaysWhetherItFinished() = runBlocking {
        val app = WebApp("Chores", URI("https://$host/"), membershipID = "m1", sharedBy = "Riley", dataStoreID = storeID)
        val keys = PushKeys(File(root, "push-keys.json"), KeySeal.random(), sealing)
        keys.key(host, owner = false, create = true)
        val hanging = Mailbox(relay, { awaitCancellation() }, store, MailboxLedger(File(root, "hanging.json")), File(root, "hanging"), sealing)
        // On the clock: the fetches run on Dispatchers.IO.
        fun refresh(mailbox: Mailbox) = MailboxRefresh(mailbox, keys, sealing, store, apps = { listOf(app) }, accessEnded = {}, this, hasPilotLight = { true })
        assertTrue("finished", refresh(mailbox).backgroundWork(10.seconds))
        assertFalse("ended by its time", refresh(hanging).backgroundWork(1.seconds))
    }

    /** A wake cut short by Firebase's time, before its own limit ends it, still leaves a job for what didn't fit. */
    @Test
    fun testAWakeCutShortLeavesTheRestToAJob() = runBlocking {
        val app = WebApp("Chores", URI("https://$host/"), membershipID = "m1", sharedBy = "Riley", dataStoreID = storeID)
        val keys = PushKeys(File(root, "push-keys.json"), KeySeal.random(), sealing)
        keys.key(host, owner = false, create = true)
        val hanging = Mailbox(relay, { awaitCancellation() }, store, MailboxLedger(File(root, "hanging.json")), File(root, "hanging"), sealing)
        fun refresh(mailbox: Mailbox) = MailboxRefresh(mailbox, keys, sealing, store, apps = { listOf(app) }, accessEnded = {}, this, hasPilotLight = { true })
        var jobs = 0
        withTimeoutOrNull(1.seconds) { refresh(hanging).wake(null) { jobs += 1 } }
        assertEquals("cut short", 1, jobs)
        refresh(mailbox).wake(null) { jobs += 1 }
        assertEquals("finished in its time", 1, jobs)
    }

    /**
     * A wake's record is taken while the copy is on screen: its pages close first, as when access
     * ends, rather than the record waiting for a fetch that may never come while the phone is offline.
     * A late one, older than the copy this phone took since, leaves it open, and one made before a
     * copy brought direct closes it, as its `seq` alone orders it.
     */
    @Test
    fun testAWakesRevocationClosesTheOpenCopy() = runTest {
        val ledger = MailboxLedger(File(root, "open.json"))
        val mailbox = Mailbox(relay, relayStub.send, store, ledger, File(root, "staged"), sealing)
        val host = "wake.tailabc123.ts.net"
        val app = WebApp("Chores", URI("https://$host/"), membershipID = "m1", sharedBy = "Riley")
        val keys = PushKeys(File(root, "push-keys.json"), KeySeal.random(), sealing)
        CopyStore.shared = store
        commitDirect(made = "2026-10-23T18:40:00Z", into = app.dataStoreID, at = Instant.now())
        val page = KeepWarmSession(app, { null }, backgroundScope)
        assertNotNull(page.open(app.name))
        val closed = mutableListOf<String>()
        val refresh = MailboxRefresh(
            mailbox, keys, sealing, store, apps = { listOf(app) }, accessEnded = {}, backgroundScope, hasPilotLight = { true },
            closePages = {
                closed += it.name
                page.drop()
            },
        )
        val key = keys.key(host, owner = false, create = true)!!
        fun off(seq: Int, made: String) = sealing.seal(
            JsonObject(
                mapOf(
                    "version" to JsonPrimitive(1), "kind" to JsonPrimitive("off"), "host" to JsonPrimitive(host), "seq" to JsonPrimitive(seq),
                    "made" to JsonPrimitive(made), "whoami" to JsonObject(mapOf("userId" to JsonPrimitive(MailboxVectors.person))), "entries" to JsonArray(emptyList()),
                ),
            ).toString().toByteArray(),
            key,
        )
        ledger.set(MailboxLedger.Record(2, null, app.dataStoreID.toString()), refresh.target(app)!!.slot)
        assertNotEquals(Mailbox.Outcome.Off, refresh.revoke(off(seq = 1, made = "2026-10-23T18:45:00Z")))
        assertEquals("a late wake leaves the copy open", emptyList<String>(), closed)
        assertEquals(Mailbox.Outcome.Off, refresh.revoke(off(seq = 3, made = "2026-10-23T18:35:00Z")))
        assertEquals("an off made before the direct copy", listOf("Chores"), closed)
        assertNull("the copy is gone", store.copy(app.dataStoreID))
    }

    /**
     * A wake ends though a second open of the copy begins while its revocation closes the first:
     * no copy opens while its store's revocation is under way, so the second open gets none, the
     * wait for the copy to close ends, and the revocation takes the copy. Once that page closed, the
     * revoked copy could otherwise open again until the next ask of the mailbox.
     */
    @Test
    fun testAWakeEndsInItsLimitWithItsRevocationApplied() = runTest {
        val ledger = MailboxLedger(File(root, "reopen.json"))
        val mailbox = Mailbox(relay, relayStub.send, store, ledger, File(root, "staged"), sealing)
        val host = "reopen.tailabc123.ts.net"
        val app = WebApp("Chores", URI("https://$host/"), membershipID = "m1", sharedBy = "Riley")
        val keys = PushKeys(File(root, "push-keys.json"), KeySeal.random(), sealing)
        CopyStore.shared = store
        commitDirect(made = "2026-10-23T18:40:00Z", into = app.dataStoreID, at = Instant.now())
        val first = KeepWarmSession(app, { null }, backgroundScope)
        val second = KeepWarmSession(app, { null }, backgroundScope)
        assertNotNull(first.open(app.name))
        val reopening = CompletableDeferred<Deferred<Instant?>>()
        val refresh = MailboxRefresh(
            mailbox, keys, sealing, store, apps = { listOf(app) }, accessEnded = {}, backgroundScope, hasPilotLight = { true },
            closePages = {
                first.drop()
                reopening.complete(backgroundScope.async { second.open(app.name) })
            },
        )
        val key = keys.key(host, owner = false, create = true)!!
        val record = sealing.seal(
            JsonObject(
                mapOf(
                    "version" to JsonPrimitive(1), "kind" to JsonPrimitive("off"), "host" to JsonPrimitive(host), "seq" to JsonPrimitive(3),
                    "made" to JsonPrimitive("2026-10-23T18:45:00Z"), "whoami" to JsonObject(mapOf("userId" to JsonPrimitive(MailboxVectors.person))), "entries" to JsonArray(emptyList()),
                ),
            ).toString().toByteArray(),
            key,
        )
        ledger.set(MailboxLedger.Record(2, null, app.dataStoreID.toString()), refresh.target(app)!!.slot)
        try {
            val waking = backgroundScope.async { refresh.wake(record) {} }
            assertNull("the second open gets no copy", reopening.await().await())
            val ended = withContext(Dispatchers.Default) { withTimeoutOrNull(10.seconds) { waking.await() } }
            assertNotNull("the wake finished within its limit", ended)
            assertNull("the revoked copy is gone from the mailbox's store", store.copy(app.dataStoreID))
        } finally {
            second.close()
        }
    }

    /** A test that fails after 30 seconds rather than wait for good on a gate never reached or released. */
    private fun bounded(test: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(30.seconds) { test() } }

    /**
     * A wake's fixture for CG-7: [refresh] over a mailbox whose next body request, once [hold]
     * arms it, waits until released. [mailboxSealing] opens manifests for the mailbox only.
     */
    private inner class Waking(scope: CoroutineScope, mailboxSealing: Sealing = sealing) {
        val app = WebApp("Chores", URI("https://$host/"), membershipID = "m1", sharedBy = "Riley", dataStoreID = storeID)
        val keys = PushKeys(File(root, "push-keys.json"), KeySeal.random(), sealing)
        val pushKey = keys.key(host, owner = false, create = true)!!
        val ledgerFile = File(root, "cg7.json")
        val stagingFolder = File(root, "cg7-staged/${storeID.toString().uppercase()}")
        private var gate: (suspend () -> Unit)? = null
        val mailbox = Mailbox(
            relay,
            { request ->
                if (request.url.encodedPath.startsWith("/v1/box/c/")) gate?.also { gate = null }?.invoke()
                relayStub.send(request)
            },
            store, MailboxLedger(ledgerFile), File(root, "cg7-staged"), mailboxSealing,
        )
        val ended = mutableListOf<WebApp>()
        /** What closing the app's pages does. */
        var closing: (WebApp) -> Unit = {}
        val refresh = MailboxRefresh(
            mailbox, keys, sealing, store, apps = { listOf(app) }, accessEnded = { ended += it }, scope, hasPilotLight = { true },
            closePages = { closing(it) },
        )
        val slot = refresh.target(app)!!.slot
        var rested = 0
        private val delivery = PushDelivery({ keys.all() }, sealing, FakeNotices(), PushSeen(MemoryStore()), { true }) { r -> refresh.wake(r) { rested += 1 } }

        val seq get() = MailboxLedger(ledgerFile).read()?.get(slot)?.seq
        val copyMade get() = store.copy(storeID)?.manifest?.made

        /** The relay's manifest becomes a copy with [seq], made [ago] seconds back. */
        fun serveCopy(seq: Long, ago: Long = 3600) {
            relayStub.answers["/v1/box/m/$slot"] = FetchResponse(200, sealing.seal(remade("copy", agoText(ago), seq = seq), pushKey), mapOf("ETag" to "\"c$seq\""))
        }

        fun record(kind: String, seq: Long): ByteArray = sealing.seal(remade(kind, agoText(60), seq = seq), pushKey)

        /** A wake carrying [record], through the delivery a push takes. */
        suspend fun wake(record: ByteArray) = delivery.receive(mapOf("w" to "1", "r" to Base64.getEncoder().encodeToString(record)))

        /** The next body request waits for the returned release, completing the first once it's waiting; past cancellation too if not [cancellable]. */
        fun hold(cancellable: Boolean = true): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            gate = {
                reached.complete(Unit)
                if (cancellable) release.await() else withContext(NonCancellable) { release.await() }
            }
            return reached to release
        }

        fun state(older: Any?) = "older fetch: $older, copy here made: $copyMade, ledger seq: $seq, staged: ${stagingFolder.exists()}, " +
            "rest called: $rested, access ended: ${ended.map { it.name }}"

        private fun agoText(seconds: Long) = Instant.now().minusSeconds(seconds).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()
    }

    /**
     * CG-7: a wake's `off` that comes while an older mailbox fetch holds the store, its manifest
     * read and its body on the way, ends that fetch and is taken: the copy is gone and the ledger
     * holds the off's `seq`.
     */
    @Test
    fun testAWakesOffIsTakenThoughAnOlderFetchHoldsTheStore() = bounded { wakeDuringAnOlderFetch("off") }

    /** CG-7: the same for a `removed`, which also ends access. */
    @Test
    fun testAWakesRemovedIsTakenThoughAnOlderFetchHoldsTheStore() = bounded { wakeDuringAnOlderFetch("removed") }

    private suspend fun CoroutineScope.wakeDuringAnOlderFetch(kind: String) {
        val w = Waking(this)
        w.serveCopy(10)
        val (reached, release) = w.hold()
        val older = async { w.refresh.fetch(w.app) }
        reached.await()
        w.wake(w.record(kind, 20))
        val restedAtWakeEnd = w.rested
        release.complete(Unit)
        val state = w.state(older.await()) + ", rest at wake end: $restedAtWakeEnd"
        assertNull("the copy is gone ($state)", w.copyMade)
        assertEquals("R's seq is in the ledger ($state)", 20L, w.seq)
        if (kind == "removed") assertEquals("access ended ($state)", listOf(w.app), w.ended)
    }

    /** CG-7: a wake's `off` during a fetch staging a copy while the phone is locked takes what was staged, and its `seq` stays. */
    @Test
    fun testAWakesRevocationEndsALockedStagingFetch() = bounded {
        val w = Waking(this)
        seal.locked = true
        w.serveCopy(10)
        val (reached, release) = w.hold()
        val older = async { w.refresh.fetch(w.app) }
        reached.await()
        w.wake(w.record("off", 20))
        release.complete(Unit)
        val state = w.state(older.await())
        assertFalse("nothing staged is left ($state)", w.mailbox.hasStaged(storeID) || w.stagingFolder.exists())
        assertEquals("R's seq is in the ledger ($state)", 20L, w.seq)
    }

    /** CG-7: a wake's `off` while a copy staged when locked is committed at unlock ends the commit, and the copy goes. */
    @Test
    fun testAWakesRevocationEndsFinishStagedAtUnlock() = bounded {
        val w = Waking(this)
        seal.locked = true
        w.serveCopy(10)
        assertEquals(Mailbox.Outcome.Staged, w.refresh.fetch(w.app))
        // Its body comes from the relay, so the commit waits on the way.
        assertTrue(File(w.stagingFolder, MailboxVectors.CHUNK).delete())
        seal.locked = false
        val (reached, release) = w.hold()
        val older = async { w.refresh.finishStaged() }
        reached.await()
        w.wake(w.record("off", 20))
        release.complete(Unit)
        older.await()
        val state = w.state(null)
        assertNull("the copy is gone ($state)", w.copyMade)
        assertFalse("nothing staged is left ($state)", w.mailbox.hasStaged(storeID) || w.stagingFolder.exists())
        assertEquals("R's seq is in the ledger ($state)", 20L, w.seq)
    }

    /** CG-7: a wake's `off` during a direct fetch's wait to settle ends that fetch, and the mailbox's copy goes. */
    @Test
    fun testAWakesRevocationEndsADirectFetchsSettleWait() = bounded {
        val w = Waking(this)
        w.serveCopy(10)
        assertEquals(Mailbox.Outcome.Updated, w.refresh.fetch(w.app))
        CopyStore.shared = store
        // An hour on, when a new copy is due.
        KeepWarmSession.refreshIfDue(w.app, { null }, this, now = Instant.now().plusSeconds(3600))
        assertNotNull("the direct fetch waits to settle", KeepWarmSession.fetches[storeID])
        w.wake(w.record("off", 20))
        val state = w.state(KeepWarmSession.fetches[storeID])
        assertNull("the direct fetch ended ($state)", KeepWarmSession.fetches[storeID])
        assertNull("the copy is gone ($state)", w.copyMade)
        assertEquals("R's seq is in the ledger ($state)", 20L, w.seq)
    }

    /** CG-7: a wake's record older than one taken cancels no fetch under way, which brings a newer copy. */
    @Test
    fun testAStaleRecordCancelsNoFetchInFlight() = bounded {
        val w = Waking(this)
        // Taken with no copy here, so the fetch below asks for its body.
        assertEquals(Mailbox.Outcome.Off, w.refresh.revoke(w.record("off", 30)))
        stillFetchedThroughAWake(w, w.record("off", 20))
    }

    /** CG-7: a wake's record already taken, carried again, cancels no fetch under way. */
    @Test
    fun testAReplayedRecordCancelsNoFetchInFlight() = bounded {
        val w = Waking(this)
        w.serveCopy(10)
        assertEquals(Mailbox.Outcome.Updated, w.refresh.fetch(w.app))
        val off = w.record("off", 20)
        assertEquals(Mailbox.Outcome.Off, w.refresh.revoke(off))
        stillFetchedThroughAWake(w, off)
    }

    /** A fetch of a copy with `seq` 40 under way, and a wake with [record] during it, after which that copy is here. */
    private suspend fun CoroutineScope.stillFetchedThroughAWake(w: Waking, record: ByteArray) {
        w.serveCopy(40, ago = 1800)
        val (reached, release) = w.hold()
        val older = async { w.refresh.fetch(w.app) }
        reached.await()
        w.wake(record)
        release.complete(Unit)
        val state = w.state(older.await())
        assertEquals("the fetch under way ran on ($state)", Mailbox.Outcome.Updated, older.await())
        assertNotNull("its copy is here ($state)", w.copyMade)
        assertEquals("its seq is in the ledger ($state)", 40L, w.seq)
    }

    /** CG-7: two revocations of one store at once, each reading the ledger before the other writes, leave the later `seq` whichever came first. */
    @Test
    fun testTwoRevocationsAtOnceKeepTheLaterSeq() = bounded { twoRevocationsAtOnce(higherFirst = false) }

    /** CG-7: the same, the later one arriving first. */
    @Test
    fun testTwoRevocationsAtOnceInTheOtherOrderKeepTheLaterSeq() = bounded { twoRevocationsAtOnce(higherFirst = true) }

    /**
     * An `off` with `seq` 20 and a `removed` with 25 for one store at once. Each waits as its
     * manifest is opened to be applied, having read the ledger, until both have: the 25 then
     * writes first.
     */
    private suspend fun CoroutineScope.twoRevocationsAtOnce(higherFirst: Boolean) {
        val held = ConcurrentHashMap<Long, Pair<CompletableDeferred<Unit>, CountDownLatch>>()
        val opened = ConcurrentHashMap<Long, Int>()
        val holding = object : Sealing by sealing {
            override fun openManifest(privateKey: ByteArray, sealed: ByteArray): ByteArray {
                val plain = sealing.openManifest(privateKey, sealed)
                val seq = MailboxManifest.decode(plain)?.seq
                // The first opening is the check before closing a page (Mailbox.ends), the second the apply.
                val hold = seq?.let(held::get)
                if (hold != null && opened.merge(seq, 1, Int::plus) == 2) {
                    hold.first.complete(Unit)
                    hold.second.await(10, TimeUnit.SECONDS)
                }
                return plain
            }
        }
        val w = Waking(this, holding)
        w.serveCopy(10)
        assertEquals(Mailbox.Outcome.Updated, w.refresh.fetch(w.app))
        for (seq in listOf(20L, 25L)) held[seq] = CompletableDeferred<Unit>() to CountDownLatch(1)
        val off = w.record("off", 20)
        val removed = w.record("removed", 25)
        try {
            val first = async { w.refresh.revoke(if (higherFirst) removed else off) }
            val second = async { w.refresh.revoke(if (higherFirst) off else removed) }
            val (lower, higher) = if (higherFirst) second to first else first to second
            val both = withTimeoutOrNull(5.seconds) { held.values.forEach { it.first.await() } }
            assertNotNull("both revocations read the ledger before either wrote (${w.state(null)}, opened: $opened)", both)
            held.getValue(25).second.countDown()
            assertEquals(Mailbox.Outcome.Removed, higher.await())
            held.getValue(20).second.countDown()
            assertEquals(Mailbox.Outcome.Off, lower.await())
        } finally {
            held.values.forEach { it.second.countDown() }
        }
        val state = w.state(null)
        assertNull("the copy is gone ($state)", w.copyMade)
        assertEquals("the later seq is in the ledger ($state)", 25L, w.seq)
        assertEquals("access ended ($state)", listOf(w.app), w.ended)
    }

    /** CG-7: a second revocation while the fetch the first ended still commits waits for it as the first does, and the later `seq` stays. */
    @Test
    fun testASecondRevocationWaitsForTheFetchTheFirstEnded() = bounded { secondRevocationDuringACommit(higherFirst = false) }

    /** CG-7: the same, the later one arriving first. */
    @Test
    fun testASecondRevocationInTheOtherOrderWaitsForTheFetchTheFirstEnded() = bounded { secondRevocationDuringACommit(higherFirst = true) }

    /** An `off` with `seq` 20 and a `removed` with 25 while a fetch commits a copy with 22, past its last check for cancellation. */
    private suspend fun CoroutineScope.secondRevocationDuringACommit(higherFirst: Boolean) {
        val w = Waking(this)
        val committing = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        seal.committing = {
            seal.committing = null
            committing.complete(Unit)
            release.await(10, TimeUnit.SECONDS)
        }
        w.serveCopy(22, ago = 1800)
        val older = async { w.refresh.fetch(w.app) }
        val off = w.record("off", 20)
        val removed = w.record("removed", 25)
        val (first, second) = try {
            committing.await()
            val first = async { w.refresh.revoke(if (higherFirst) removed else off) }
            // Once the first has ended the fetch, and waits for it.
            withTimeoutOrNull(5.seconds) { while (KeepWarmSession.fetches[storeID]?.isCancelled == false) delay(10) }
            val second = async { w.refresh.revoke(if (higherFirst) off else removed) }
            assertNull("the second waits for the fetch to end (${w.state(null)})", withTimeoutOrNull(1.seconds) { second.await() })
            first to second
        } finally {
            release.countDown()
        }
        older.await()
        first.await()
        second.await()
        val state = w.state(null)
        assertNull("the copy is gone ($state)", w.copyMade)
        assertEquals("the later seq is in the ledger ($state)", 25L, w.seq)
        assertEquals("access ended ($state)", listOf(w.app), w.ended)
    }

    /**
     * CG-9: a wake whose limit passes while it waits for the fetch it ended, one past its last
     * check for cancellation, still takes its record once that fetch ends, and still has a job
     * finish its work: the taking runs in the refresh's own scope, which the cut doesn't reach.
     */
    @Test
    fun testAWakesLimitPassingDuringTheJoinStillTakesTheRecord() = bounded {
        val taking = Job(coroutineContext.job)
        val w = Waking(CoroutineScope(coroutineContext + taking))
        val committing = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        seal.committing = {
            seal.committing = null
            committing.complete(Unit)
            release.await(10, TimeUnit.SECONDS)
        }
        w.serveCopy(10)
        val older = async { w.refresh.fetch(w.app) }
        var rested = 0
        val joining = try {
            committing.await()
            val waking = launch { w.refresh.wake(w.record("off", 20)) { rested += 1 } }
            withTimeoutOrNull(5.seconds) { while (KeepWarmSession.fetches[storeID]?.isCancelled == false) delay(10) }.also {
                waking.cancel()
                waking.join()
            }
        } finally {
            release.countDown()
        }
        older.await()
        // The taking itself, which outlives the wake.
        taking.complete()
        taking.join()
        val state = w.state(null)
        assertNotNull("the wake stopped the fetch under way and waited for it ($state)", joining)
        assertNull("the copy is gone ($state)", w.copyMade)
        assertEquals("the record's seq is in the ledger ($state)", 20L, w.seq)
        assertEquals("rest was called once", 1, rested)
    }

    /**
     * A wake whose limit passes while a copy it closed is still opening returns, and its record
     * is taken once that open ends, with no other open let in meanwhile: the copy is gone, the
     * ledger holds the record's `seq`, and a `removed` ends access.
     */
    @Test
    fun testAWakesLimitPassingWhileACopyOpensStillTakesTheRecord() = bounded {
        val taking = Job(coroutineContext.job)
        val w = Waking(CoroutineScope(coroutineContext + taking))
        CopyStore.shared = store
        commitDirect(made = "2026-10-23T18:40:00Z", into = storeID, at = Instant.now())
        val first = KeepWarmSession(w.app, { null }, this)
        val second = KeepWarmSession(w.app, { null }, this)
        // The first open waits as its page makes way, past the wake's limit.
        val clearing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val opening = async { first.open(w.app.name, clear = { clearing.complete(Unit); release.await(); true }) }
        clearing.await()
        val closed = CompletableDeferred<Unit>()
        w.closing = { first.drop(); closed.complete(Unit) }
        var rested = 0
        val waking = launch { w.refresh.wake(w.record("removed", 20)) { rested += 1 } }
        val shown = try {
            closed.await()
            waking.cancel()
            assertNotNull("the wake waited past its limit for the copy to close", withTimeoutOrNull(1.seconds) { waking.join() })
            second.open(w.app.name).also { assertNull("the record was taken before the open it waits on ended", w.seq) }
        } finally {
            release.complete(Unit)
        }
        assertNull("a copy opened while its record was being taken", shown)
        assertNull("the open the record closed came to nothing", opening.await())
        taking.complete()
        taking.join()
        second.close()
        val state = w.state(null)
        assertFalse("the copy still counts as showing ($state)", KeepWarmSession.isShowing(storeID))
        assertNull("the copy is gone ($state)", w.copyMade)
        assertEquals("the record's seq is in the ledger ($state)", 20L, w.seq)
        assertEquals("access ended ($state)", listOf(w.app), w.ended)
        assertEquals("rest was called once", 1, rested)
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
        val delivery = PushDelivery({ keys.all() }, sealing, FakeNotices(), PushSeen(MemoryStore()), { true }) { it?.let { record -> refresh.revoke(record) } }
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
        fun registration() = PushRegistration(keys, preferences, nodes, CoroutineScope(Dispatchers.Unconfined), FakeNotices(), FakeAddress(), { emptyList() }, io = Dispatchers.Unconfined)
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
            PushRegistration(keys, preferences, nodes, backgroundScope, FakeNotices(), FakeAddress(), { emptyList() }, io = StandardTestDispatcher(testScheduler)).registerIfDue(app) { { answer.also { answered.complete(Unit) } } }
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
        PushRegistration(keys, preferences, nodes, backgroundScope, FakeNotices(), FakeAddress(), { emptyList() }, io = StandardTestDispatcher(testScheduler)).registerIfDue(app) { { notFound.also { answered.complete(Unit) } } }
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

    /** A locked wake counts a body two entries share once against the free space a download must leave. */
    @Test
    fun testStagingCountsASharedBodyOnce() = runTest {
        val plain = Json.parseToJsonElement(MailboxVectors.plain("copy").decodeToString()).jsonObject
        val entry = plain.getValue("entries").jsonArray[0].jsonObject
        val shared = JsonObject(plain + ("entries" to JsonArray(listOf(entry, JsonObject(entry + ("path" to JsonPrimitive("/again")))))))
        relayStub.answers["/v1/box/m/${target.slot}"] = FetchResponse(200, sealing.seal(shared.toString().toByteArray(), key), mapOf("ETag" to "\"1\""))
        val size = entry.getValue("size").jsonPrimitive.content.toLong()
        // Room for the body once, not twice.
        store.freeBytes = { PageDownloads.FREE_SPACE_FLOOR + size * 3 / 2 }
        assertEquals(Mailbox.Outcome.Staged, mailbox.refresh(target, unlocked = false, now))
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

    /** A mailbox copy shows until its `maxAge` after it was made, and from a day before. */
    @Test
    fun testAMailboxCopyShowsForItsMaxAge() = runTest {
        serveCopy(made = "2026-10-23T18:30:00Z", seq = 1761244200001, etag = "\"2\"", maxAge = JsonPrimitive(86_400))
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        val made = Instant.parse("2026-10-23T18:30:00Z")
        assertEquals(made, store.stamp(storeID, now)?.fetched)
        assertNotNull(store.stamp(storeID, made.plusSeconds(86_399)))
        assertNull("too old to show", store.stamp(storeID, made.plusSeconds(86_400)))
        assertNotNull("a day behind", store.stamp(storeID, made.minusSeconds(86_400)))
        assertNull("more than a day behind", store.stamp(storeID, made.minusSeconds(86_401)))
    }

    /** A relay serving a copy made a day before its `maxAge` gives it one more day, and refused once it's that old. */
    @Test
    fun testAMailboxCopyShowsForItsMaxAgeFromWhenItWasMade() = runTest {
        serveCopy(made = "2026-10-18T08:00:00Z", seq = 1761244200001, etag = "\"2\"", maxAge = JsonPrimitive(604_800))
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        val end = now.plus(java.time.Duration.ofDays(1))
        assertNotNull("one more day", store.copy(storeID, end.minusSeconds(1)))
        assertNull("deleted at its age", store.copy(storeID, end))
        assertEquals(Mailbox.Outcome.Refused, mailbox.refresh(target, unlocked = true, end))
        assertNull(store.copy(storeID, end))
    }

    /**
     * A copy from its computer whose `maxAge` doesn't decode makes no manifest: it fails, and the
     * copy here stays, as it does for any fetch that doesn't decode. One that decodes brings its limit.
     */
    @Test
    fun testACopyWithABadMaxAgeFailsAndTheCopyHereStays() = runTest {
        assertEquals(CopyFetcher.Outcome.Updated, commitDirect(made = "2026-10-23T10:00:00Z", into = storeID))
        for (field in badMaxAges) {
            assertEquals("maxAge $field", CopyFetcher.Outcome.Failed, commitDirect(made = "2026-10-23T20:00:00Z", into = storeID, maxAge = field))
            assertEquals("the copy here, maxAge $field", AdminAPI.parseDate("2026-10-23T10:00:00Z"), store.copy(storeID, now)?.manifest?.made)
        }
        assertEquals(CopyFetcher.Outcome.Updated, commitDirect(made = "2026-10-23T20:00:00Z", into = storeID, maxAge = JsonPrimitive(604_800)))
        assertEquals(7.days, store.stamp(storeID, now)?.maxAge)
    }

    /**
     * A mailbox copy whose `maxAge` doesn't decode makes no manifest: it's never shown, and the
     * copy here stays, as it does for any mailbox copy that doesn't decode. An `off` or a
     * `removed` ignores the field.
     */
    @Test
    fun testABadMaxAgeRefusesTheCopyAndARevocationIgnoresIt() = runTest {
        assertEquals(CopyFetcher.Outcome.Updated, commitDirect(made = "2026-10-23T10:00:00Z", into = storeID))
        for ((n, field) in badMaxAges.withIndex()) {
            serveCopy(made = "2026-10-23T20:00:00Z", seq = 1761244200001 + n, etag = "\"$n\"", maxAge = field)
            assertEquals("maxAge $field", Mailbox.Outcome.Failed, mailbox.refresh(target, unlocked = true, now))
            assertEquals("the copy here, maxAge $field", AdminAPI.parseDate("2026-10-23T10:00:00Z"), store.copy(storeID, now)?.manifest?.made)
        }
        for ((n, revocation) in listOf("off" to Mailbox.Outcome.Off, "removed" to Mailbox.Outcome.Removed).withIndex()) {
            assertEquals(CopyFetcher.Outcome.Updated, commitDirect(made = "2026-10-23T10:00:00Z", into = storeID))
            val (kind, outcome) = revocation
            val sealed = sealing.seal(remade(kind, "2026-10-23T21:00:00Z", 1761244300000 + n, MailboxVectors.person.takeIf { kind == "off" }, maxAge = JsonPrimitive("soon")), key)
            relayStub.answers["/v1/box/m/${target.slot}"] = FetchResponse(200, sealed, mapOf("ETag" to "\"$kind\""))
            assertEquals(kind, outcome, mailbox.refresh(target, unlocked = true, now))
            assertNull(kind, store.copy(storeID, now))
        }
    }

    private val badMaxAges = listOf(JsonPrimitive(0), JsonPrimitive(-1), JsonPrimitive(1.5), JsonPrimitive("604800"), JsonPrimitive(true), JsonPrimitive(BigInteger.TWO.pow(64)))

    /** A newer mailbox copy brings its own limit, longer or shorter than the one it replaces. */
    @Test
    fun testANewerMailboxCopyReplacesTheLimit() = runTest {
        val made = Instant.parse("2026-10-23T18:30:00Z")
        serveCopy(made = "2026-10-23T18:30:00Z", seq = 1761244200001, etag = "\"1\"", maxAge = JsonPrimitive(86_400))
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, made))
        assertEquals(1.days, store.stamp(storeID, made)?.maxAge)
        serveCopy(made = "2026-10-23T18:31:00Z", seq = 1761244260000, etag = "\"2\"")
        assertEquals("longer", Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, made.plusSeconds(60)))
        assertNotNull(store.copy(storeID, made.plus(java.time.Duration.ofDays(2))))
        serveCopy(made = "2026-10-23T18:32:00Z", seq = 1761244320000, etag = "\"3\"", maxAge = JsonPrimitive(86_400))
        assertEquals("shorter", Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, made.plusSeconds(120)))
        assertNull(store.copy(storeID, made.plusSeconds(120 + 86_400)))
    }

    /** A copy staged while the phone is locked takes its `maxAge` as it's committed after the unlock. */
    @Test
    fun testAStagedCopyTakesItsMaxAgeAtTheUnlock() = runTest {
        serveCopy(made = "2026-10-23T18:30:00Z", seq = 1761244200001, etag = "\"2\"", maxAge = JsonPrimitive(86_400))
        assertEquals(Mailbox.Outcome.Staged, mailbox.refresh(target, unlocked = false, now))
        relayStub.answers.clear()
        assertEquals(Mailbox.Outcome.Updated, mailbox.finishStaged(target, now))
        assertEquals(1.days, store.stamp(storeID, now)?.maxAge)
        val end = Instant.parse("2026-10-24T18:30:00Z")
        assertNotNull(store.copy(storeID, end.minusSeconds(1)))
        assertNull("aged by its maxAge", store.copy(storeID, end))
    }

    /**
     * While the phone is locked its copies go by their files' dates, at 30 days whatever their
     * `maxAge`: a copy's own age applies at the next read once it's unlocked.
     */
    @Test
    fun testALockedCopysLimitAppliesAtTheNextUnlockedRead() = runTest {
        serveCopy(made = "2026-10-23T18:30:00Z", seq = 1761244200001, etag = "\"2\"", maxAge = JsonPrimitive(86_400))
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        val made = Instant.parse("2026-10-23T18:30:00Z")
        store.directory(storeID).walk().forEach { it.setLastModified(made.toEpochMilli()) }
        relaunch()
        seal.refusing = true
        store.warm(made.plus(java.time.Duration.ofDays(2)))
        assertTrue("swept by its maxAge while locked", store.exists(storeID))
        seal.refusing = false
        store.warm(made.plus(java.time.Duration.ofDays(2)))
        assertFalse("kept past its maxAge once unlocked", store.exists(storeID))

        assertEquals("the same seq, with the copy gone", Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        store.directory(storeID).walk().forEach { it.setLastModified(made.toEpochMilli()) }
        relaunch()
        seal.refusing = true
        store.warm(made.plus(java.time.Duration.ofDays(30)))
        assertFalse("kept past 30 days while locked", store.exists(storeID))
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

    /**
     * A newer copy's stage cut short by the wake's time leaves the copy staged before it whole:
     * the phone unlocks to that copy, and nothing of the newer one comes in with it.
     */
    @Test
    fun testAStageCutShortKeepsTheCopyStagedBefore() = runTest {
        val hanging = "/v1/box/c/BBBBBBBBBBBBBBBBBBBBBB"
        val wake = Mailbox(relay, { if (it.url.encodedPath == hanging) awaitCancellation() else relayStub.send(it) }, store, MailboxLedger(File(root, "wake.json")), File(root, "staged"), sealing)
        assertEquals(Mailbox.Outcome.Staged, wake.refresh(target, unlocked = false, now))
        val plain = Json.parseToJsonElement(remade("copy", made = "2026-10-23T19:30:00Z", seq = 1761247800000).decodeToString()).jsonObject
        val entry = plain.getValue("entries").jsonArray[0].jsonObject
        fun added(letter: Char) = JsonObject(
            entry + mapOf(
                "path" to JsonPrimitive("/$letter"), "body" to JsonPrimitive("$letter".repeat(64)), "size" to JsonPrimitive(4),
                "chunk" to JsonPrimitive("$letter".uppercase().repeat(22)),
            ),
        )
        val newer = JsonObject(plain + ("entries" to JsonArray(listOf(entry, added('a'), added('b')))))
        relayStub.answers["/v1/box/m/${target.slot}"] = FetchResponse(200, sealing.seal(newer.toString().toByteArray(), key), mapOf("ETag" to "\"2\""))
        relayStub.answers["/v1/box/c/AAAAAAAAAAAAAAAAAAAAAA"] = FetchResponse(200, ByteArray(4))
        assertNull("cut short", withTimeoutOrNull(1.seconds) { wake.refresh(target, unlocked = false, now) })
        val folder = File(root, "staged/${storeID.toString().uppercase()}")
        assertTrue("the newer copy's first body came", File(folder, "AAAAAAAAAAAAAAAAAAAAAA").exists())
        relayStub.answers.clear()
        assertEquals(Mailbox.Outcome.Updated, wake.finishStaged(target, now))
        val copy = store.copy(storeID, now)
        assertEquals("the copy staged before", AdminAPI.parseDate("2026-10-23T18:30:00Z"), copy?.manifest?.made)
        assertEquals("whole", listOf("/"), copy?.manifest?.entries?.map { it.path })
        assertEquals(MailboxVectors.bodyPlain, bodyText())
        assertFalse("no body of the newer copy", store.hasBody("a".repeat(64), storeID))
        assertFalse("nothing left staged", folder.exists())
    }

    /**
     * CG-10: a stage of one version that fails after another's failed leaves none of the first's
     * bodies that no copy names, and the copy staged before both keeps its own: the unlock commits
     * it whole.
     */
    @Test
    fun testAReplacementsStageKeepsOnlyWhatItsCopiesName() = runTest {
        assertEquals(Mailbox.Outcome.Staged, mailbox.refresh(target, unlocked = false, now))
        val plain = Json.parseToJsonElement(remade("copy", made = "2026-10-23T19:30:00Z", seq = 1761247800000).decodeToString()).jsonObject
        val entry = plain.getValue("entries").jsonArray[0].jsonObject
        fun added(letter: Char) = JsonObject(
            entry + mapOf(
                "path" to JsonPrimitive("/$letter"), "body" to JsonPrimitive("$letter".repeat(64)), "size" to JsonPrimitive(4),
                "chunk" to JsonPrimitive("$letter".uppercase().repeat(22)),
            ),
        )
        // Each version's start page has a body of its own, which comes, and its second body never does.
        fun serveVersion(first: Char, second: Char, etag: String) {
            val start = JsonObject(added(first) + ("path" to JsonPrimitive("/")))
            val version = JsonObject(plain + ("entries" to JsonArray(listOf(start, added(second)))))
            relayStub.answers["/v1/box/m/${target.slot}"] = FetchResponse(200, sealing.seal(version.toString().toByteArray(), key), mapOf("ETag" to etag))
            relayStub.answers["/v1/box/c/${"$first".uppercase().repeat(22)}"] = FetchResponse(200, ByteArray(4))
        }
        val folder = File(root, "staged/${storeID.toString().uppercase()}")
        serveVersion('a', 'b', "\"2\"")
        assertEquals(Mailbox.Outcome.Failed, mailbox.refresh(target, unlocked = false, now))
        assertTrue("version A's first body came", File(folder, "AAAAAAAAAAAAAAAAAAAAAA").exists())
        serveVersion('c', 'd', "\"3\"")
        assertEquals(Mailbox.Outcome.Failed, mailbox.refresh(target, unlocked = false, now))
        assertFalse("none of version A's bodies stays", File(folder, "AAAAAAAAAAAAAAAAAAAAAA").exists())
        assertTrue("version B's first body stays for its next try", File(folder, "CCCCCCCCCCCCCCCCCCCCCC").exists())
        assertTrue("the copy staged before keeps its body", File(folder, MailboxVectors.CHUNK).exists())
        relayStub.answers.clear()
        assertEquals(Mailbox.Outcome.Updated, mailbox.finishStaged(target, now))
        val kept = store.copy(storeID, now)
        assertEquals("the copy staged before", AdminAPI.parseDate("2026-10-23T18:30:00Z"), kept?.manifest?.made)
        assertEquals("whole", listOf("/"), kept?.manifest?.entries?.map { it.path })
        assertEquals(MailboxVectors.bodyPlain, bodyText())
    }

    /**
     * A revocation takes what was staged before it writes anything of its own, so one whose ledger
     * write fails leaves no copy for the unlock to commit.
     */
    @Test
    fun testARevocationWhoseWriteFailsLeavesNothingStaged() = runTest {
        assertEquals(Mailbox.Outcome.Staged, mailbox.refresh(target, unlocked = false, now))
        // No file can replace a folder that isn't empty.
        val ledger = File(root, "mailbox.json")
        assertTrue(File(ledger, "held").mkdirs())
        serve("off", etag = "\"2\"")
        assertEquals(Mailbox.Outcome.Off, mailbox.refresh(target, unlocked = false, now))
        assertTrue("its write failed", ledger.isDirectory)
        relayStub.answers.clear()
        assertNull("nothing staged", mailbox.finishStaged(target, now))
        assertNull(store.copy(storeID, now))
    }

    /**
     * A stage that can't take away the staged ETag stops before it writes the newer manifest, so
     * the ETag left never names a manifest it didn't come with, and the copy staged before stays.
     */
    @Test
    fun testAStageThatCantClearTheETagKeepsTheManifestItHad() = runTest {
        assertEquals(Mailbox.Outcome.Staged, mailbox.refresh(target, unlocked = false, now))
        // No delete takes a folder that isn't empty.
        val etag = File(root, "staged/${storeID.toString().uppercase()}/etag")
        assertTrue(etag.delete() && File(etag, "held").mkdirs())
        val newer = remade("copy", made = "2026-10-23T19:30:00Z", seq = 1761247800000)
        relayStub.answers["/v1/box/m/${target.slot}"] = FetchResponse(200, sealing.seal(newer, key), mapOf("ETag" to "\"2\""))
        assertEquals(Mailbox.Outcome.Failed, mailbox.refresh(target, unlocked = false, now))
        relayStub.answers.clear()
        assertEquals(Mailbox.Outcome.Updated, mailbox.finishStaged(target, now))
        assertEquals("the copy staged before", AdminAPI.parseDate("2026-10-23T18:30:00Z"), store.copy(storeID, now)?.manifest?.made)
    }

    /** The copy kept is whichever of the direct and mailbox copies was made later. */
    @Test
    fun testAnOlderCopyDoesntReplaceANewerOne() = runTest {
        commitDirect(made = "2026-10-24T08:00:00Z", into = storeID)
        assertEquals(Mailbox.Outcome.Unchanged, mailbox.refresh(target, unlocked = true, now))
        assertEquals(AdminAPI.parseDate("2026-10-24T08:00:00Z"), store.copy(storeID, now)?.manifest?.made)
    }

    /**
     * A copy from the computer for the phone's person replaces the one here though made before
     * it, as its current build: after a move, the connector may hand on the copy another of the
     * new person's phones brought first. One for anyone else is refused until a whoami takes the
     * phone for them, as one whose manifest answered before a move and lands after the whoami that
     * told of it.
     */
    @Test
    fun testACopyForAnotherPersonReplacesANewerOne() = runTest {
        assertEquals(CopyFetcher.Outcome.Updated, commitDirect(made = "2026-10-24T08:00:00Z", into = storeID, person = "guest:p-annie"))
        assertEquals(CopyFetcher.Outcome.Updated, commitDirect(made = "2026-10-24T07:00:00Z", into = storeID, person = "guest:p-annie"))
        assertEquals("Sam's copy came in before a whoami took the phone for him", CopyFetcher.Outcome.Failed, commitDirect(made = "2026-10-24T06:00:00Z", into = storeID))
        look(MailboxVectors.person)
        assertEquals(CopyFetcher.Outcome.Updated, commitDirect(made = "2026-10-24T06:00:00Z", into = storeID))
        assertEquals(MailboxVectors.person, store.stamp(storeID, now)?.person)
    }

    /**
     * After a look takes this phone for someone else and drops the copy built for the person
     * before, none of theirs comes in, though the relay still holds the one this phone took and,
     * with the copy gone, neither its ETag nor its seq stops it: not from the mailbox, after a
     * relaunch too. A look that takes the phone for them again lets theirs in.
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
        look(MailboxVectors.person)
        assertEquals("taken for them again, the phone kept theirs out", Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
    }

    /**
     * A move by mistake and back while the computer can't be reached: the look that took this
     * phone for Annie dropped Sam's copy and brought hers. The relay can then serve Sam's copy
     * made before that look, until the connector's next round replaces it, which can't be told
     * from one made after a move back without the computer's clock: it doesn't come in, and
     * Annie's goes too, lest it show to Sam. His comes in once a look takes the phone for him
     * again.
     */
    @Test
    fun testADroppedPersonsCopyComesInAtTheNextLook() = runTest {
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        look("guest:p-annie")
        commitDirect(made = "2026-10-23T19:00:00Z", into = storeID, person = "guest:p-annie")
        serveCopy(made = "2026-10-23T18:45:00Z", seq = 1761244200001, etag = "\"2\"")
        assertEquals(Mailbox.Outcome.Refused, mailbox.refresh(target, unlocked = true, now))
        assertFalse("Sam's copy from before the move came in, or Annie's stayed", store.exists(storeID))
        look(MailboxVectors.person)
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        assertEquals(MailboxVectors.person, store.stamp(storeID, now)?.person)
    }

    /**
     * What a look whose whoami takes this phone for [person], in front, so after the stamps' read,
     * leaves the store, as its record and the drop it starts (KeepWarmSession.dropCopy), for tests
     * of the store alone.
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

    /** Serves the vectors' copy as its computer would make it at [made], under [seq], sealed to this phone's key, built for [person], its one page at [path], with [maxAge] if given. */
    private fun serveCopy(made: String, seq: Long, etag: String, person: String = MailboxVectors.person, path: String? = null, maxAge: JsonElement? = null) {
        relayStub.answers["/v1/box/m/${target.slot}"] = FetchResponse(200, sealing.seal(remade("copy", made, seq, person, path = path, maxAge = maxAge), key), mapOf("ETag" to etag))
    }

    /** A newer copy without this phone's start page is never shown, and the copy here goes as an `off` takes it: the phone holds the newest its slot says, or nothing. */
    @Test
    fun testANewerCopyWithoutTheStartPageDeletesTheCopyHere() = runTest {
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        serveCopy(made = "2026-10-23T19:00:00Z", seq = 1761244200001, etag = "\"2\"", path = "/other")
        assertEquals(Mailbox.Outcome.Off, mailbox.refresh(target, unlocked = true, now))
        assertNull(store.copy(storeID, now))
    }

    /** A copy without the start page older than the copy here by its `seq` changes nothing. */
    @Test
    fun testAnOlderCopyWithoutTheStartPageChangesNothing() = runTest {
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        serveCopy(made = "2026-10-23T18:00:00Z", seq = 1761244199999, etag = "\"0\"", path = "/other")
        assertEquals(Mailbox.Outcome.Refused, mailbox.refresh(target, unlocked = true, now))
        assertEquals(MailboxVectors.bodyPlain, bodyText())
    }

    /**
     * A copy without the start page for the person this phone is, made before their copy came
     * direct, takes it as such an `off` does, by its `seq`. That spends the `seq`, so served
     * again it takes no copy that came direct since.
     */
    @Test
    fun testACopyWithoutTheStartPageMadeBeforeTheCopyHereDeletesTheCopyHere() = runTest {
        look("guest:p-annie")
        assertEquals(CopyFetcher.Outcome.Updated, commitDirect(made = "2026-10-24T08:00:00Z", into = storeID, person = "guest:p-annie"))
        serveCopy(made = "2026-10-23T19:00:00Z", seq = 1761244200001, etag = "\"2\"", person = "guest:p-annie", path = "/other")
        assertEquals(Mailbox.Outcome.Off, mailbox.refresh(target, unlocked = true, now))
        assertNull(store.copy(storeID, now))
        assertEquals(CopyFetcher.Outcome.Updated, commitDirect(made = "2026-10-24T08:00:00Z", into = storeID, person = "guest:p-annie"))
        assertEquals(Mailbox.Outcome.Failed, mailbox.refresh(target, unlocked = true, now))
        assertEquals("taken twice", AdminAPI.parseDate("2026-10-24T08:00:00Z"), store.copy(storeID, now)?.manifest?.made)
    }

    /**
     * A copy without the start page for the person this phone was before a move, made before the
     * new person's copy came direct at the look, takes it, as such an `off` does.
     */
    @Test
    fun testACopyWithoutTheStartPageForAnotherPersonDeletesTheCopyHere() = runTest {
        look("guest:p-annie")
        assertEquals(CopyFetcher.Outcome.Updated, commitDirect(made = "2026-10-24T08:00:00Z", into = storeID, person = "guest:p-annie"))
        serveCopy(made = "2026-10-23T19:00:00Z", seq = 1761244200001, etag = "\"2\"", path = "/other")
        assertEquals(Mailbox.Outcome.Off, mailbox.refresh(target, unlocked = true, now))
        assertNull(store.copy(storeID, now))
    }

    /**
     * A phone whose start page isn't `/`, as for an app added by an address with a path: a newer
     * copy with that page replaces the copy here, and one without it deletes it, though it holds
     * `/`, which the computer counts as the start page. That is the cost when the page fails for
     * a moment, as during a deploy: the next copy that has it is taken and shown.
     */
    @Test
    fun testAStartPageElsewhereMissingFromANewerCopyDeletesTheCopyHere() = runTest {
        target = Mailbox.Target(host, storeID, "/recipes", key, target.slot)
        serveCopy(made = "2026-10-23T18:30:00Z", seq = 1761244200000, etag = "\"1\"", path = "/recipes")
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        serveCopy(made = "2026-10-23T19:00:00Z", seq = 1761244200001, etag = "\"2\"", path = "/recipes")
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        assertEquals(AdminAPI.parseDate("2026-10-23T19:00:00Z"), store.copy(storeID, now)?.manifest?.made)
        serveCopy(made = "2026-10-23T19:30:00Z", seq = 1761244200002, etag = "\"3\"")
        assertEquals(Mailbox.Outcome.Off, mailbox.refresh(target, unlocked = true, now))
        assertNull("the copy outlived its start page", store.copy(storeID, now))
        serveCopy(made = "2026-10-23T20:00:00Z", seq = 1761244200003, etag = "\"4\"", path = "/recipes")
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        val copy = store.copy(storeID, now)!!
        assertNotNull(copy.manifest.entry("/recipes"))
        assertEquals(AdminAPI.parseDate("2026-10-23T20:00:00Z"), copy.manifest.made)
    }

    /** An `off` record for [person] (none for null), made at [made], under [seq], sealed to this phone's key: the vectors' unless given. */
    private fun offRecord(person: String?, made: String = "2026-10-23T18:32:00Z", seq: Long = 1761244320000, whoami: JsonElement? = null): ByteArray {
        val plain = Json.parseToJsonElement(remade("off", made, seq, person).decodeToString()).jsonObject
        val record = when {
            whoami != null -> plain + ("whoami" to whoami)
            person == null -> plain - "whoami"
            else -> plain
        }
        return sealing.seal(JsonObject(record).toString().toByteArray(), key)
    }

    /** Serves an `off` record for [person] (none for null), or with [whoami] as given, made at [made], under [seq], sealed to this phone's key. */
    private fun serveOff(made: String, seq: Long, person: String?, whoami: JsonElement? = null) {
        relayStub.answers["/v1/box/m/${target.slot}"] = FetchResponse(200, offRecord(person, made, seq, whoami), mapOf("ETag" to "\"$seq\""))
    }

    /**
     * An `off` for the person this phone is, made before the copy here, as by a computer whose
     * clock was set back since, still wipes it, by fetch and by a wake, which says first that it
     * would: its `seq` alone orders it.
     */
    @Test
    fun testAnOffMadeBeforeTheCopyHereStillWipesIt() = runTest {
        commitDirect(made = "2026-10-24T08:00:00Z", into = storeID)
        serve("off")
        assertEquals(Mailbox.Outcome.Off, mailbox.refresh(target, unlocked = true, now))
        assertNull(store.copy(storeID, now))

        tearDown()
        setUp()
        commitDirect(made = "2026-10-24T08:00:00Z", into = storeID)
        val record = sealing.seal(MailboxVectors.plain("off"), key)
        assertTrue("a wake's closes the copy on screen first", mailbox.ends(record, target))
        assertEquals(Mailbox.Outcome.Off, mailbox.revoke(record, target, now))
        assertNull(store.copy(storeID, now))
    }

    /**
     * An `off` already taken, read again or replayed by a wake, leaves a copy that came direct
     * since: its `seq` is spent.
     */
    @Test
    fun testAnOffTakenAgainLeavesANewerDirectCopy() = runTest {
        serveOff("2026-10-23T18:32:00Z", 1761244320000, MailboxVectors.person)
        assertEquals(Mailbox.Outcome.Off, mailbox.refresh(target, unlocked = true, now))
        commitDirect(made = "2026-10-24T08:00:00Z", into = storeID)
        serveOff("2026-10-23T18:32:00Z", 1761244320000, MailboxVectors.person)
        assertEquals("a fetch's read again", Mailbox.Outcome.Unchanged, mailbox.refresh(target, unlocked = true, now))
        assertEquals(MailboxVectors.bodyPlain, bodyText())
        val record = offRecord(MailboxVectors.person)
        assertFalse("a wake's leaves the copy on screen", mailbox.ends(record, target))
        assertEquals(Mailbox.Outcome.Unchanged, mailbox.revoke(record, target, now))
        assertEquals(MailboxVectors.bodyPlain, bodyText())
    }

    /**
     * An `off` for someone other than the person this phone is at its computer, as after a move
     * while it was away, wipes the copy here whatever its clock, by fetch and by a locked phone's
     * wake, which says first that it would: the copy is the person's before.
     */
    @Test
    fun testAnOffForSomeoneElseWipesTheCopyWhateverItsClock() = runTest {
        commitDirect(made = "2026-10-24T08:00:00Z", into = storeID)
        serveOff("2026-10-23T18:32:00Z", 1761244320000, "guest:p-annie")
        assertEquals(Mailbox.Outcome.Off, mailbox.refresh(target, unlocked = true, now))
        assertNull(store.copy(storeID, now))

        tearDown()
        setUp()
        commitDirect(made = "2026-10-24T08:00:00Z", into = storeID)
        val record = offRecord("guest:p-annie")
        assertTrue("a wake's leaves the copy on screen", mailbox.ends(record, target))
        assertEquals(Mailbox.Outcome.Off, mailbox.revoke(record, target, now))
        assertNull(store.copy(storeID, now))
    }

    /**
     * A phone moved twice while it was away, from Sam to Annie and on to Riley, takes the `off`
     * naming each, made before its copy, and holds no copy after: it is Sam's still, until a look
     * says otherwise.
     */
    @Test
    fun testAPhoneMovedTwiceWhileAwayTakesEachOff() = runTest {
        commitDirect(made = "2026-10-24T08:00:00Z", into = storeID)
        serveOff("2026-10-23T18:32:00Z", 1761244320000, "guest:p-annie")
        assertEquals(Mailbox.Outcome.Off, mailbox.refresh(target, unlocked = true, now))
        serveOff("2026-10-23T18:20:00Z", 1761244320001, "guest:p-riley")
        assertEquals(Mailbox.Outcome.Off, mailbox.refresh(target, unlocked = true, now))
        assertFalse("the copy outlived the moves", store.exists(storeID))
        assertEquals(MailboxVectors.person, store.person(storeID))
    }

    /**
     * An `off` that names no one, as whoami reads no one, is a manifest this phone can't use, as
     * one it can't decode: by fetch and by wake it fails, the copy and the ledger stay as they
     * were, and a wake's leaves the copy on screen.
     */
    @Test
    fun testAnOffNamingNoOneIsNotTaken() = runTest {
        mailbox.refresh(target, unlocked = true, now)
        val noOne = listOf(
            "no whoami" to null, "a null whoami" to JsonNull, "an empty whoami" to JsonObject(emptyMap()),
            "a userId that isn't a string" to JsonObject(mapOf("userId" to JsonPrimitive(7))), "an empty userId" to JsonObject(mapOf("userId" to JsonPrimitive(""))),
        )
        for ((says, whoami) in noOne) {
            serveOff("2026-10-23T18:45:00Z", 1761244320000, null, whoami)
            assertEquals(says, Mailbox.Outcome.Failed, mailbox.refresh(target, unlocked = true, now))
            val record = offRecord(null, made = "2026-10-23T18:45:00Z", whoami = whoami)
            assertFalse(says, mailbox.ends(record, target))
            assertEquals(says, Mailbox.Outcome.Failed, mailbox.revoke(record, target, now))
            assertEquals(says, MailboxVectors.bodyPlain, bodyText())
        }
        serveOff("2026-10-23T18:45:00Z", 1761244320000, MailboxVectors.person)
        assertEquals("the one naming no one moved the ledger", Mailbox.Outcome.Off, mailbox.refresh(target, unlocked = true, now))
    }

    /**
     * A copy held while this phone is no one yet, as an invite's starter is (`names = false`),
     * goes with an `off` made before it: it may be anyone's, so no clock keeps it.
     */
    @Test
    fun testAnOffWipesACopyHeldBeforeThePhoneHasAPerson() = runTest {
        val body = MailboxVectors.bodyPlain
        store.writeBody(body.toByteArray(), MailboxVectors.bodySHA256, storeID)
        store.commit(manifest(listOf(Answer("/", body = body)), made = "2026-10-24T08:00:00Z", person = MailboxVectors.person), now, storeID, names = false)
        assertNull(store.person(storeID))
        serveOff("2026-10-23T18:32:00Z", 1761244320000, MailboxVectors.person)
        assertEquals(Mailbox.Outcome.Off, mailbox.refresh(target, unlocked = true, now))
        assertNull(store.copy(storeID, now))
    }

    /** A `removed` made before the copy here, as by a computer whose clock was set back since, still ends access, by fetch and by wake: its `seq` alone orders it. */
    @Test
    fun testARemovedMadeBeforeTheCopyHereStillEndsAccess() = runTest {
        commitDirect(made = "2026-10-24T08:00:00Z", into = storeID)
        serve("removed")
        assertEquals(Mailbox.Outcome.Removed, mailbox.refresh(target, unlocked = true, now))
        assertNull(store.copy(storeID, now))

        tearDown()
        setUp()
        commitDirect(made = "2026-10-24T08:00:00Z", into = storeID)
        assertEquals(Mailbox.Outcome.Removed, mailbox.revoke(sealing.seal(MailboxVectors.plain("removed"), key), target, now))
        assertNull(store.copy(storeID, now))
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

    /**
     * A wake in a launch whose stamps aren't read yet, as before [CopyStore.warm] is done, still
     * leaves the newer direct copy on disk where it is.
     */
    @Test
    fun testAMailboxCopyDoesntReplaceANewerDirectOneBeforeTheStampsAreRead() = runTest {
        commitDirect(made = "2026-10-24T08:00:00Z", into = storeID)
        relaunch()
        assertEquals(Mailbox.Outcome.Unchanged, mailbox.refresh(target, unlocked = true, now))
        assertEquals(AdminAPI.parseDate("2026-10-24T08:00:00Z"), store.copy(storeID, now)?.manifest?.made)
    }

    /** A revocation after a copy from ahead of the phone's clock came is taken by its `seq`, made before the copy came or after. */
    @Test
    fun testARevocationAfterACopyFromAheadOfThePhonesClockApplies() = runTest {
        commitDirect(made = "2026-10-25T08:00:00Z", into = storeID)
        val later = now.plusSeconds(3600)
        assertEquals(Mailbox.Outcome.Off, mailbox.revoke(sealing.seal(MailboxVectors.plain("off"), key), target, later))
        assertNull(store.copy(storeID, later))
        commitDirect(made = "2026-10-25T08:00:00Z", into = storeID, at = later)
        assertEquals(Mailbox.Outcome.Removed, mailbox.revoke(sealing.seal(remade("removed", "2026-10-24T08:30:00Z", seq = 1761244320001), key), target, later))
        assertNull(store.copy(storeID, later))
    }

    /**
     * A copy made while its computer's clock ran ahead, staged while the phone was locked and taken
     * at the unlock, goes with a newer `off` for the phone's own person made before that unlock,
     * though the copy was made after it: its `seq` alone orders it.
     */
    @Test
    fun testANewerOffWipesACopyFromAheadTakenAtTheUnlock() = runTest {
        serveCopy(made = "2026-10-24T10:00:00Z", seq = 1761244200001, etag = "\"2\"")
        assertEquals(Mailbox.Outcome.Staged, mailbox.refresh(target, unlocked = false, now))
        val unlock = now.plusSeconds(3600)
        assertEquals(Mailbox.Outcome.Updated, mailbox.finishStaged(target, unlock))
        serveOff("2026-10-24T08:30:00Z", 1761244200002, MailboxVectors.person)
        assertEquals(Mailbox.Outcome.Off, mailbox.refresh(target, unlocked = true, unlock))
        assertNull(store.copy(storeID, unlock))
    }

    /**
     * Android only: a revocation needs no Keystore key, as a locked phone's copies refuse it from
     * Android 15: the ledger and what was staged are plain files, and wiping only deletes.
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

    /**
     * The connector pads a copy or a starter that would seal to a KiB or less past it, so the
     * relay never lets one into the room it keeps for revocations: each opens and reads as the
     * unpadded one, the starter's signature over its pad included. The copy's seal is the core's,
     * which android/core holds to these vectors, so here its JSON is read.
     */
    @Test
    fun testAPaddedCopyAndStarterReadAsUnpadded() {
        fun read(plain: ByteArray) = MailboxManifest.decode(plain)!!.let {
            listOf(it.kind, it.host, it.seq, it.made, it.expires, it.invite, it.person, it.entries.map { e -> listOf(e.body, e.chunk, e.key) })
        }
        val copy = MailboxVectors.padded("copy", "plain")
        assertTrue(copy.contains("\"pad\":"))
        assertEquals(read(MailboxVectors.plain("copy")), read(copy.toByteArray()))
        val keyHash = MessageDigest.getInstance("SHA-256").digest(MailboxVectors.starter("authKey").toByteArray())
        val starterKey = sealing.starterKey(keyHash, MailboxVectors.starter("host"))
        val signer = Base64.getUrlDecoder().decode(MailboxVectors.starter("signingKey"))
        val plain = sealing.openStarter(starterKey, signer, Base64.getDecoder().decode(MailboxVectors.padded("starter", "sealed")))
        assertEquals(MailboxVectors.padded("starter", "plain"), plain.decodeToString())
        assertTrue(plain.decodeToString().contains("\"pad\":"))
        assertEquals(read(MailboxVectors.starter("plain").toByteArray()), read(plain))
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
        assertNull("the starter's invite doesn't name the person: the first whoami does", store.person(opened.storeID))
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

    /**
     * An age expiry while the mailbox brings a newer copy leaves the store to it, as it does
     * a direct fetch: it would take the bodies brought so far, or the copy just committed.
     */
    @Test
    fun testAnExpiryWaitsForTheMailboxsFetch() = runTest {
        val direct = commitDirect(made = "2026-10-23T10:00:00Z", into = storeID, at = now.minusMillis(CopyStore.maxAge.inWholeMilliseconds).plusSeconds(60))
        assertEquals(CopyFetcher.Outcome.Updated, direct)
        // The mailbox's copy brings its body, rather than finding it here.
        assertTrue(File(store.directory(storeID), MailboxVectors.bodySHA256).delete())
        var kept: Boolean? = null
        relayStub.onRequest = { request ->
            if (request.url.encodedPath.startsWith("/v1/box/c/")) {
                store.warm(now.plusSeconds(120))
                kept = store.directory(storeID).exists()
            }
        }
        assertEquals(Mailbox.Outcome.Updated, mailbox.refresh(target, unlocked = true, now))
        assertEquals("the expiry took the store from under the fetch", true, kept)
    }

    /**
     * A refresh ages the copy here by the clock it's given, as a replay's is: one young by that
     * clock stays through a fetch that fails, though the phone's own clock has it past its age,
     * and the bodies neither copy names still go.
     */
    @Test
    fun testARefreshAgesTheCopyHereByItsOwnClock() = runTest {
        val fetched = now.minus(java.time.Duration.ofDays(10))
        assertEquals(CopyFetcher.Outcome.Updated, commitDirect(made = "2026-10-14T08:00:00Z", into = storeID, at = fetched))
        assertTrue("past its age by the phone's clock", java.time.Duration.between(fetched, Instant.now()).toMillis() >= CopyStore.maxAge.inWholeMilliseconds)
        val stray = File(store.directory(storeID), "f".repeat(64)).apply { writeBytes(ByteArray(1)) }
        // The mailbox's copy brings its body, which the relay doesn't have.
        assertTrue(File(store.directory(storeID), MailboxVectors.bodySHA256).delete())
        relayStub.answers.remove("/v1/box/c/${MailboxVectors.CHUNK}")
        assertEquals(Mailbox.Outcome.Failed, mailbox.refresh(target, unlocked = true, now))
        assertEquals("the copy here", AdminAPI.parseDate("2026-10-14T08:00:00Z"), store.copy(storeID, now)?.manifest?.made)
        assertFalse("collected", stray.exists())
    }

    /** Android only: the same for a fetch from the computer, as CopyFetcher brings a body the copy here lacks. */
    @Test
    fun testAnExpiryWaitsForTheDirectFetch() = runTest {
        assertEquals(CopyFetcher.Outcome.Updated, commitDirect(made = "2026-10-23T10:00:00Z", into = storeID, at = now.minusMillis(CopyStore.maxAge.inWholeMilliseconds).plusSeconds(60)))
        assertTrue(File(store.directory(storeID), MailboxVectors.bodySHA256).delete())
        var kept: Boolean? = null
        relayStub.onRequest = { request ->
            if (request.url.encodedPath == "/__ovenlight/copy/${MailboxVectors.bodySHA256}") {
                store.warm(now.plusSeconds(120))
                kept = store.directory(storeID).exists()
            }
        }
        assertEquals(CopyFetcher.Outcome.Updated, commitDirect(made = "2026-10-24T07:00:00Z", into = storeID))
        assertEquals("the expiry took the store from under the fetch", true, kept)
    }

    /** A copy brought from the computer (CopyFetcher), made at [made], which came at [at], built for [person], with [maxAge] if given. */
    private suspend fun commitDirect(made: String, into: UUID, at: Instant = now, person: String = MailboxVectors.person, maxAge: JsonElement? = null): CopyFetcher.Outcome {
        val body = MailboxVectors.bodyPlain
        relayStub.answers["/__ovenlight/copy"] = FetchResponse(200, manifest(listOf(Answer("/", body = body)), made = made, person = person, maxAge = maxAge))
        relayStub.answers["/__ovenlight/copy/${MailboxVectors.bodySHA256}"] = FetchResponse(200, body.toByteArray())
        return CopyFetcher.refresh(host, "/", into, relayStub.send, store, at)
    }

    /**
     * The mailbox simulator's traces (connector/testdata/mailbox/traces.json, which its
     * TestMailboxSimulatorTraces keeps current, and which says what they cover): each phone's
     * slot reads, wakes and opens, replayed through the real Mailbox and CopyStore on the trace's
     * clock, leave after every step what the simulator's model of the phones holds.
     */
    @Test
    fun testReplaysTheSimulatorsTraces() = runTest {
        fun seconds(at: Instant?) = at?.epochSecond?.toString() ?: "none"
        fun state(person: String?, made: Instant?, fetched: Instant?, maxAge: Long, whoami: String?, seq: Long, stored: Boolean) =
            "copy ${person ?: "none"} made ${seconds(made)} fetched ${seconds(fetched)} for ${maxAge}s, taken for ${whoami ?: "no one"}, seq $seq ${if (stored) "stored" else "unstored"}"
        val traces = Json.parseToJsonElement(File(System.getProperty("ovenlight.mailboxTraces")!!).readText()).jsonArray.map { it.jsonObject }
        assertTrue(traces.isNotEmpty())
        // Every step that differs, as XCTAssertEqual goes on past one.
        val differ = mutableListOf<String>()
        for ((n, trace) in traces.withIndex()) {
            val dir = File(root, "replay-$n")
            val store = CopyStore(File(dir, "copies"), seal)
            val ledger = MailboxLedger(File(dir, "mailbox.json"))
            val mailbox = Mailbox(relay, relayStub.send, store, ledger, File(dir, "staged"), sealing)
            val key = sealing.newPushKey()
            val target = Mailbox.Target(trace.string("host")!!, UUID.randomUUID(), trace.string("start")!!, key, sealing.slotName(sealing.publicKey(key)))
            val manifests = trace.getValue("manifests").jsonArray.map { it.jsonPrimitive.content.toByteArray() }
            relayStub.answers.clear()
            (trace["bodies"] as? JsonObject)?.forEach { (chunk, body) ->
                relayStub.answers["/v1/box/c/$chunk"] = FetchResponse(200, Base64.getDecoder().decode(body.jsonPrimitive.content))
            }
            for ((index, step) in trace.getValue("steps").jsonArray.map { it.jsonObject }.withIndex()) {
                val now = step.date("now")!!
                val sealed = step.int("manifest")?.let { sealing.seal(manifests[it.toInt()], key) }
                // A copy 30 days old ages out first, as the app's next look at it would have it.
                store.copy(target.storeID, now)
                when (step.string("kind")) {
                    // onPersonID's see, then KeepWarmSession.dropCopy's rule when it says the person changed.
                    "opens" -> if (store.see(step.string("person")!!, target.storeID) && store.stamp(target.storeID, now)?.person != store.person(target.storeID)) {
                        store.remove(target.storeID)
                    }
                    "read" -> {
                        relayStub.answers["/v1/box/m/${target.slot}"] = sealed?.let { FetchResponse(200, it) } ?: FetchResponse(404)
                        mailbox.refresh(target, unlocked = true, now)
                    }
                    else -> mailbox.revoke(sealed!!, target, now)
                }
                val stamp = store.stamp(target.storeID, now)
                val record = ledger.read()?.get(target.slot)
                val held = step.getValue("held").jsonObject
                // The held copy's maxAge, which a trace leaves out at 30 days.
                val month = CopyStore.maxAge.inWholeSeconds
                val phone = state(stamp?.person, stamp?.made, stamp?.fetched, stamp?.maxAge?.inWholeSeconds ?: month, store.person(target.storeID), record?.seq ?: 0, record?.store != null)
                val model = state(
                    held.string("person"), held.date("made"), held.date("fetched"), held.int("maxAge") ?: month, held.string("whoami"), held.int("seq")!!, held.boolean("stored")!!,
                )
                if (phone != model) {
                    differ += "seed ${trace.int("seed")}, phone ${trace.string("phone")}, step $index (${step.string("kind")}: ${step.string("branch")}): model $model, phone $phone"
                }
            }
        }
        assertEquals("", differ.joinToString("\n"))
    }
}

/**
 * The vectors' [kind] manifest as its computer would make it at [made], with [seq] if given, a copy
 * built for [person] if given, and for [host] if given.
 */
internal fun remade(kind: String, made: String, seq: Long? = null, person: String? = null, host: String? = null, path: String? = null, maxAge: JsonElement? = null): ByteArray {
    val plain = Json.parseToJsonElement(MailboxVectors.plain(kind).decodeToString()).jsonObject
    val whoami = person?.let { mapOf("whoami" to JsonObject(plain.getValue("whoami").jsonObject + ("userId" to JsonPrimitive(it)))) } ?: emptyMap()
    val entries = path?.let { mapOf("entries" to JsonArray(plain.getValue("entries").jsonArray.map { JsonObject(it.jsonObject + ("path" to JsonPrimitive(path))) })) } ?: emptyMap()
    val changed = listOfNotNull("made" to JsonPrimitive(made), seq?.let { "seq" to JsonPrimitive(it) }, host?.let { "host" to JsonPrimitive(it) }, maxAge?.let { "maxAge" to it })
    return JsonObject(plain + changed + whoami + entries).toString().toByteArray()
}
