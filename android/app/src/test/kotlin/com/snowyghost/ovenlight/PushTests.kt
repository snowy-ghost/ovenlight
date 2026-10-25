package com.snowyghost.ovenlight

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.net.URI
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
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

/**
 * Pilot Light's push keys and registrations, as `PushTests.swift` has them. Android has no push
 * address yet, so every registration goes without one.
 */
class PushTests {
    @get:Rule
    val temp = TemporaryFolder()

    private val sealing = FakeSealing()
    private val keys by lazy { PushKeys(File(temp.root, "push-keys.json"), KeySeal.random(), sealing) }

    private fun registration(preferences: KeyValueStore = MemoryStore()): PushRegistration {
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        return PushRegistration(keys, preferences, nodes, CoroutineScope(Dispatchers.Unconfined))
    }

    @Test
    fun testTheBody() {
        val body = PushRegistration.body("k")
        assertEquals(
            "no address, so its connector seals copies for the key and sends nothing",
            JsonObject(mapOf("key" to JsonPrimitive("k"), "alerts" to JsonPrimitive(false), "wakes" to JsonPrimitive(false), "sleep" to JsonPrimitive(false))),
            json(body),
        )
        assertEquals("the same registration, byte for byte", body, PushRegistration.body("k"))
        assertEquals(JsonObject(mapOf("key" to JsonPrimitive("k"), "remove" to JsonPrimitive(true))), json(PushRegistration.removal("k")))
    }

    /** A phone with no push address still registers its key, so its connector seals copies for it. */
    @Test
    fun testRegistersWithoutAToken() {
        val app = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val preferences = MemoryStore()
        val due = registration(preferences).due(app)
        val key = keys.key(app.host, owner = true, create = false)!!
        assertEquals(PushRegistration.body(keys.publicKey(key)) to null, due)
        CopyMisses(preferences).note(CopyMisses.Kind.Old, app.host)
        assertEquals("and the copies missed since", CopyMisses.Counts(old = 1), registration(preferences).due(app)?.second)
    }

    @Test
    fun testPostingReadsTheConnectorsAnswer() = runTest {
        val body = PushRegistration.body("k")
        val notFound = """{"error":"404 page not found","code":"not_found"}""".toByteArray()
        for ((answer, want) in listOf(
            FetchResponse(200, "{}".toByteArray()) to PushRegistration.Outcome.Registered,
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
