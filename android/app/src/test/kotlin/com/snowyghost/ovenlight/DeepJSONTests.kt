package com.snowyghost.ovenlight

import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JSON from outside the app nested thousands deep, as only a modified connector or a hostile
 * page sends it: each reader takes it as malformed, on a thread with Android's default stack.
 */
class DeepJSONTests {
    private val depth = 10_000

    private fun arrays(depth: Int) = "[".repeat(depth) + "]".repeat(depth)

    private fun objects(depth: Int) = "{\"a\":".repeat(depth) + "1" + "}".repeat(depth)

    /** [work] on a thread with a 1 MB stack, as Dispatchers.Default and IO run it on a phone. An Error it throws fails the test. */
    private fun <T> onAndroidStack(work: () -> T): T {
        var result: Result<T>? = null
        val thread = Thread(null, { result = runCatching(work) }, "android", 1L shl 20)
        thread.start()
        thread.join()
        return result!!.getOrThrow()
    }

    @Test
    fun testJSONNestedPast64IsMalformed() {
        assertEquals(64, MAX_JSON_DEPTH)
        for (nested in listOf(::arrays, ::objects)) {
            parseJSON(nested(64))
            assertThrows(SerializationException::class.java) { parseJSON(nested(65)) }
        }
        assertThrows("a quote after an escaped backslash ends the string", SerializationException::class.java) { parseJSON("""["\\",${arrays(65)}]""") }
        assertEquals("brackets in a string don't count", 1, (parseJSON("""["\"${"[{".repeat(100)}\\"]""") as JsonArray).size)
    }

    /**
     * Arrays 100 deep parse on a 1 MB stack, so only the cap refuses them: each reader of JSON from
     * outside takes what it reads whole, and the same with a field 100 deep as malformed.
     */
    @Test
    fun testEachReaderTakesJSON100DeepAsMalformed() {
        val wire = File(System.getProperty("ovenlight.wireDir")!!)
        val readers: Map<String, Pair<String, (String) -> Boolean>> = mapOf(
            "web manifest" to ("""{"name":"Recipes"}""" to { json -> ManifestParser.metadata(json.toByteArray(), URI("https://$appHost/manifest.json")).name != null }),
            "Keep Warm copy" to (manifest(recipeBox).decodeToString() to { json -> CopyManifest.decode(json.toByteArray()) != null }),
            "push" to ("""{"v":1,"kind":"app","id":"m1","at":1791727327}""" to { json -> PushMessage.decode(json.toByteArray()) != null }),
            "admin answer" to (File(wire, "apps.json").readText() to { json -> runCatching { AdminAPI.decodeEach(AdminApp.decoder, json.toByteArray()).elements.isNotEmpty() }.getOrDefault(false) }),
            "admin record" to (File(wire, "invite-canceled.json").readText() to { json -> runCatching { AdminAPI.decode(AdminInvite.decoder, json.toByteArray()) }.isSuccess }),
            "admin error" to (File(wire, "error-not_found.json").readText() to { json -> AdminAPI.errorBody(json.toByteArray())?.code != null }),
            "Pilot Light status" to (File(wire, "pilot-light.json").readText() to { json -> runCatching { PilotLightStatus.decode(json.toByteArray()).refused }.getOrDefault(false) }),
            "push registration" to ("""{"push":true}""" to { json ->
                runBlocking { (PushRegistration.post("{}", appHost, send = { FetchResponse(200, json.toByteArray()) }) as? PushRegistration.Outcome.Registered)?.push == true }
            }),
            "relay reply" to ("""{"result":{"status":"sent"}}""" to { json -> runBlocking { PilotLightTest.post("https://relay.example/", { FetchResponse(200, json.toByteArray()) }, "{}") } }),
            "refund reply" to ("""{"result":"refunded"}""" to { json -> runBlocking { PilotLightRefund.post("https://relay.example/", { FetchResponse(200, json.toByteArray()) }, "play:t", "GPA.1") } != null }),
            "whoami" to (File(wire, "whoami-guest.json").readText() to { json -> GuestProbe.userID(json.toByteArray()) != null }),
            "whoami app name" to (File(wire, "whoami-guest.json").readText() to { json -> GuestProbe.appName(json.toByteArray()) != null }),
            "ovenlight.json" to ("""{"name":"Recipes","version":1}""" to { json -> OvenlightManifest.parse(json.toByteArray()) != null }),
            "claim" to (File(wire, "claim.json").readText() to { json -> Claim.interpret(200, body = json.toByteArray()) is Claim.Step.Claimed }),
            "mailbox" to ("""{"version":1,"kind":"copy","host":"$appHost","seq":1,"made":"2026-10-11T14:02:07Z","entries":[]}""" to { json -> MailboxManifest.decode(json.toByteArray()) != null }),
            "page message" to ("""{"t":"capture"}""" to { json -> PageMessage.parse(json) == PageMessage.Capture }),
            "page blob" to ("""{"href":"blob:https://$appHost/1"}""" to { json ->
                val header = json.toByteArray()
                PageMessage.blob(ByteBuffer.allocate(4).putInt(header.size).array() + header + "hello".toByteArray()) != null
            }),
            "page look" to ("""{"cover":true}""" to { json -> PageLook.decoded(json).cover }),
            "page flag" to ("""{"blank":true}""" to { json -> PageLook.isBlank(json) }),
        )
        for ((name, reader) in readers) assertTrue(name, reader.second(reader.first))
        val readDeep = readers.filter { (_, reader) -> reader.second(reader.first.replaceFirst("{", """{"x":${arrays(100)},""")) }.keys
        assertEquals("read 100 deep", emptySet<String>(), readDeep)
    }

    @Test
    fun testADeepWebManifestReadsAsNone() {
        val manifest = """{"name":"Recipes","icons":[],"x":${arrays(depth)}}""".toByteArray()
        assertEquals(ManifestParser.Metadata(), onAndroidStack { ManifestParser.metadata(manifest, URI("https://recipes.tailabc123.ts.net/manifest.json")) })
    }

    /** Nested objects parse at any depth, so commit refuses the copy rather than leave it to crash each opening. */
    @Test
    fun testADeepKeepWarmCopyIsNoWholeCopy() {
        val body = recipeBox.first().body.toByteArray()
        val manifest = """{"version":1,"made":"2026-10-11T14:02:07Z","whoami":{"userId":"guest:p-sam","x":${objects(depth)}},""" +
            """"entries":[{"path":"/","status":200,"headers":{},"body":"${CopyManifest.sha256(body)}","size":${body.size}}]}"""
        val store = CopyStore(Files.createTempDirectory("copies").toFile(), KeySeal.random())
        val id = UUID.randomUUID()
        store.writeBody(body, CopyManifest.sha256(body), id)
        onAndroidStack { assertThrows(IllegalArgumentException::class.java) { store.commit(manifest.toByteArray(), Instant.now(), id) } }
        assertNull(onAndroidStack { store.copy(id) })
        store.root.deleteRecursively()
    }

    /** `copy.json` holds the manifest one level down, so one as deep as the cap allows opens, and reads back after a relaunch. */
    @Test
    fun testAManifestAsDeepAsTheCapOpens() {
        val body = recipeBox.first().body.toByteArray()
        val manifest = """{"version":1,"made":"2026-10-11T14:02:07Z","whoami":{"userId":"guest:p-sam","x":${arrays(MAX_JSON_DEPTH - 2)}},""" +
            """"entries":[{"path":"/","status":200,"headers":{},"body":"${CopyManifest.sha256(body)}","size":${body.size}}]}"""
        val seal = KeySeal.random()
        val store = CopyStore(Files.createTempDirectory("copies").toFile(), seal)
        val id = UUID.randomUUID()
        store.writeBody(body, CopyManifest.sha256(body), id)
        store.commit(manifest.toByteArray(), Instant.now(), id)
        assertNotNull(store.copy(id))
        assertNotNull("after a relaunch", CopyStore(store.root, seal).readStamp(id))
        store.root.deleteRecursively()
    }

    @Test
    fun testADeepPushReadsAsNone() {
        val push = """{"v":1,"kind":"app","id":"m1","at":1791727327,"x":${arrays(depth)}}""".toByteArray()
        assertNull(onAndroidStack { PushMessage.decode(push) })
    }

    @Test
    fun testADeepAdminAnswerIsMalformed() {
        val apps = """[{"name":"recipes","x":${arrays(depth)}}]""".toByteArray()
        onAndroidStack { assertThrows(SerializationException::class.java) { AdminAPI.decodeEach(AdminApp.decoder, apps) } }
    }

    @Test
    fun testADeepRelayReplyIsNotSent() {
        val reply = """{"result":{"status":"sent","x":${arrays(depth)}}}""".toByteArray()
        assertFalse(onAndroidStack { runBlocking { PilotLightTest.post("https://relay.example/", { FetchResponse(200, reply) }, "{}") } })
    }

    @Test
    fun testADeepWhoamiNamesNoOne() {
        val whoami = """{"role":"guest","user":"Sam","userId":"guest:p-sam","x":${arrays(depth)}}""".toByteArray()
        assertNull(onAndroidStack { GuestProbe.userID(whoami) })
        assertNull(onAndroidStack { GuestProbe.user(whoami) })
    }
}
