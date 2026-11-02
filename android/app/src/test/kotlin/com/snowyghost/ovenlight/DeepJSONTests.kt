package com.snowyghost.ovenlight

import java.net.URI
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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
        assertEquals("brackets in a string don't count", 1, (parseJSON("""["${"[{".repeat(100)}\"\\"]""") as JsonArray).size)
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
