package com.snowyghost.ovenlight

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.Looper
import android.security.keystore.UserNotAuthenticatedException
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.math.BigInteger
import java.net.URI
import java.nio.file.Files
import java.security.InvalidKeyException
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

private fun json(data: ByteArray) = Json.parseToJsonElement(data.decodeToString()).jsonObject

private val CopyReply.text: String get() = body.decodeToString()

/** A seal that refuses its next [refusals] seals with [refusal], as Keystore does below Android 13. */
private class Refusing(key: SecretKey) : KeySeal(key) {
    var refusals = 0
    var refusal: () -> Exception = { InvalidKeyException() }

    override fun seal(plain: ByteArray, name: String): ByteArray {
        if (refusals > 0) {
            refusals--
            throw refusal()
        }
        return super.seal(plain, name)
    }
}

/**
 * Keep Warm's copies, as `KeepWarmTests.swift` has them: the manifest, the store and its seal,
 * the fetch, what a copy answers, and the words. Robolectric for the words, which read the
 * locale's date patterns.
 */
@RunWith(AndroidJUnit4::class)
class KeepWarmTests {
    private val roots = mutableListOf<File>()

    /** A temporary copy store, deleted after the test with whom its computers take the phone for, kept beside it. */
    private fun temporaryStore(seal: CopySeal = KeySeal.random()): CopyStore {
        val folder = Files.createTempDirectory("copies").toFile().also(roots::add)
        return CopyStore(File(folder, "copies"), seal)
    }

    @After
    fun tearDown() {
        roots.forEach { it.deleteRecursively() }
    }

    // The manifest

    /** An entry this build can't use costs only itself. A newer format, or more than a copy may hold, costs the whole manifest. */
    @Test
    fun testLeavesOutWhatItCantUse() {
        assertEquals(recipeBox.size, CopyManifest.decode(manifest(recipeBox))?.entries?.size)
        val good = Answer("/", body = "x")
        for ((bad, why) in listOf(
            Answer("x", body = "y") to "a relative path", Answer("//evil.example.com/", body = "y") to "another origin",
            Answer("/missing", status = 404, body = "y") to "an error", Answer("/", body = "y") to "a path again",
        )) {
            assertEquals(why, listOf("/"), CopyManifest.decode(manifest(listOf(good, bad)))?.entries?.map { it.path })
        }
        val whole = json(manifest(listOf(good)))
        val entry = (whole["entries"] as JsonArray).single().jsonObject
        fun with(entries: List<JsonObject>, version: Int = 1) =
            JsonObject(whole + mapOf("entries" to JsonArray(entries), "version" to JsonPrimitive(version))).toString().toByteArray()
        for ((key, value) in listOf("body" to JsonPrimitive("ABCD"), "size" to JsonPrimitive(CopyManifest.MAX_BODY + 1), "status" to JsonPrimitive("fine"))) {
            val bad = JsonObject(entry + mapOf(key to value, "path" to JsonPrimitive("/bad")))
            assertEquals(key, listOf("/"), CopyManifest.decode(with(listOf(entry, bad)))?.entries?.map { it.path })
        }
        assertNull("a newer format", CopyManifest.decode(with(listOf(entry), version = 2)))
        val full = JsonObject(entry + mapOf("size" to JsonPrimitive(CopyManifest.MAX_BODY)))
        assertNull("more than a copy may hold", CopyManifest.decode(with((0 until 9).map { JsonObject(full + mapOf("path" to JsonPrimitive("/$it"))) })))
    }

    /** More entries than the connector ever writes cost the whole manifest, as more bytes do. */
    @Test
    fun testAManifestWithMoreEntriesThanTheConnectorWritesIsRefused() {
        val answers = (0 until CopyManifest.MAX_ENTRIES).map { Answer("/$it", body = "$it") }
        assertEquals(CopyManifest.MAX_ENTRIES, CopyManifest.decode(manifest(answers))?.entries?.size)
        assertNull(CopyManifest.decode(manifest(answers + Answer("/more", body = "more"))))
    }

    /** A header value with a control character would split the reply it is written into: the header goes, and the rest of the copy stays. A tab is fine. */
    @Test
    fun testDropsAHeaderWhoseValueHoldsAControlCharacter() {
        val answer = Answer(
            "/", headers = mapOf(
                "Content-Type" to "text/html", "Referrer-Policy" to "no-referrer\r\nSet-Cookie: a=b",
                "X-Frame-Options" to "DENY\n", "Content-Language" to "en\u007f", "Location" to "/a\tb",
            ), body = "x",
        )
        val headers = CopyManifest.decode(manifest(listOf(answer)))?.entries?.first()?.headers
        assertEquals(mapOf("Content-Type" to "text/html", "Location" to "/a\tb"), headers)
    }

    // The store

    @Test
    fun testBodiesMustMatchTheirHash() {
        val store = temporaryStore()
        val id = UUID.randomUUID()
        assertThrows(IllegalArgumentException::class.java) { store.writeBody("soup".toByteArray(), sha("stew"), id) }
        store.writeBody("soup".toByteArray(), sha("soup"), id)
        assertTrue(store.hasBody(sha("soup"), id))
        // Through the seal: what's on disk isn't the body.
        assertFalse(File(store.directory(id), sha("soup")).readBytes().decodeToString().contains("soup"))
    }

    /** Only a live page is an opening the rating prompt counts: never the app's copy, an error or Can't Reach. */
    @Test
    fun testACopyIsNoOpeningToRate() {
        assertTrue("the live page", AppPage.opened(loaded = true, copyMade = null, error = null, cantReach = false, callsFailing = false))
        assertFalse(
            "the copy, with the computer down",
            AppPage.opened(loaded = true, copyMade = Instant.ofEpochSecond(1_000), error = null, cantReach = false, callsFailing = false),
        )
        assertFalse("can't reach after it loaded", AppPage.opened(loaded = true, copyMade = null, error = null, cantReach = true, callsFailing = false))
        assertFalse("its calls can't reach the computer", AppPage.opened(loaded = true, copyMade = null, error = null, cantReach = false, callsFailing = true))
        assertFalse("an error", AppPage.opened(loaded = true, copyMade = null, error = "Can't open", cantReach = false, callsFailing = false))
        assertFalse("not loaded yet", AppPage.opened(loaded = false, copyMade = null, error = null, cantReach = false, callsFailing = false))
    }

    /**
     * Android only: the page a lost load goes back to is one a GET loaded, followed through its
     * redirects (`/notes` to `/notes/`), which WebView never asks about. Never a POST's answer or
     * where it redirects, a page the latest request isn't for, or the share's page, wherever
     * it was redirected.
     */
    @Test
    fun testOnlyAPageAGetLoadedIsOneToGoBackTo() {
        val notes = "https://laptop.tailabc123.ts.net/notes"
        val share = "https://laptop.tailabc123.ts.net/share?text=Soup"
        fun byGet(request: Pair<String, String>?, url: String, originalUrl: String?) = AppPage.loadedByGet(request, url, originalUrl, share)
        assertTrue("a GET", byGet(notes to "GET", "$notes#top", null))
        assertTrue("redirected", byGet(notes to "GET", "$notes/", notes))
        assertFalse("a POST's answer", byGet(notes to "POST", notes, notes))
        assertFalse("a POST's redirect, its first request a POST", byGet(notes to "POST", "$notes/", notes))
        assertFalse("the next page's request", byGet("${notes}2" to "GET", notes, notes))
        assertFalse("nothing asked", byGet(null, notes, notes))
        assertFalse("the share's page", byGet(share to "GET", share, share))
        assertFalse("the share's page, redirected", byGet(share to "GET", "https://laptop.tailabc123.ts.net/share/?text=Soup", share))
    }

    @Test
    fun testACopyNeedsEveryBodyAndKeepsOnlyItsOwn() {
        val store = temporaryStore()
        val id = UUID.randomUUID()
        assertThrows("no bodies yet", IllegalArgumentException::class.java) { store.commit(manifest(recipeBox), Instant.now(), id) }
        store.writeBody("left over".toByteArray(), sha("left over"), id)
        saveCopy(recipeBox, store, id)
        val copy = store.copy(id) ?: throw AssertionError("no copy")
        assertEquals(4, copy.manifest.entries.size)
        assertEquals("Sam", copy.whoami["user"]?.jsonPrimitive?.content)
        assertEquals("h1 { color: rgb(1, 2, 3) }", copy.body(copy.manifest.entries[1])?.decodeToString())
        assertFalse("a body no entry names", store.hasBody(sha("left over"), id))
    }

    /**
     * A commit leaves the bodies it doesn't name while another fetch is under way, which may
     * be about to save a copy that names them, and the next commit takes them.
     */
    @Test
    fun testACopyKeepsTheBodiesOfAFetchStillUnderWay() = runBlocking {
        val store = temporaryStore()
        val id = UUID.randomUUID()
        store.fetching(id) {
            store.fetching(id) {
                store.writeBody("the other fetch's".toByteArray(), sha("the other fetch's"), id)
                saveCopy(recipeBox, store, id)
                assertTrue("deleted under the other fetch", store.hasBody(sha("the other fetch's"), id))
            }
            saveCopy(recipeBox, store, id)
            assertFalse("kept once only this fetch was under way", store.hasBody(sha("the other fetch's"), id))
        }
    }

    /**
     * An open counts its fetch before it reads the copy, so an expired copy read then never shows,
     * and stays whole, its bodies too, known as aged until the last fetch ends.
     */
    @Test
    fun testAnExpiredCopyStaysWholeWhileAFetchIsCounted() {
        val store = temporaryStore()
        val id = UUID.randomUUID()
        saveCopy(recipeBox, store, id, fetched = Instant.now() - CopyStore.maxAge.toJavaDuration() - java.time.Duration.ofDays(1))
        store.fetching(id, true)
        assertNull(store.copy(id))
        assertNull(store.stamp(id))
        assertTrue("known as aged", store.hasAged(id))
        assertTrue("half deleted under the fetch", File(store.directory(id), "copy.json").exists())
        assertTrue("the fetch's bodies went", store.hasBody(sha(recipeBox[0].body), id))
        store.fetching(id, false)
    }

    /** The count a page on the main thread raises and drops waits on no file work a lock is held across. */
    @Test
    fun testTheFetchCountDropsWhileTheStoreIsLocked() {
        val store = temporaryStore()
        val id = UUID.randomUUID()
        store.fetching(id, true)
        holdingTheLock(store, id) {
            val done = java.util.concurrent.CompletableFuture.runAsync { store.fetching(id, false) }
            done.get(2, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    /** An open on the main thread doesn't wait on the store's lock either: the copy is read, and the fetch counted, off it. */
    @Test
    fun testAnOpenDoesntBlockTheCallerOnTheStoresLock() = runTest {
        val app = sessionApp
        saveCopy(recipeBox, shared, app.dataStoreID)
        val session = KeepWarmSession(app, { null }, this)
        val opening = holdingTheLock(shared, app.dataStoreID, holdFor = 3) {
            val begun = System.nanoTime()
            val opening = async { session.open(app.name) }
            testScheduler.runCurrent()
            assertTrue("the caller waited on the lock", System.nanoTime() - begun < 1_500_000_000L)
            opening
        }
        assertNotNull(opening.await())
        session.close()
    }

    /** Runs [work] with the store's lock for [id] held by another thread, which lets go after [holdFor] seconds if [work] hasn't. */
    private fun <T> holdingTheLock(store: CopyStore, id: UUID, holdFor: Long = 10, work: () -> T): T {
        val locks = ReflectionHelpers.getField<java.util.concurrent.ConcurrentHashMap<UUID, Any>>(store, "locks")
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val holder = Thread { synchronized(locks.computeIfAbsent(id) { Any() }) { held.countDown(); release.await(holdFor, java.util.concurrent.TimeUnit.SECONDS) } }
        holder.start()
        held.await()
        try {
            return work()
        } finally {
            release.countDown()
            holder.join()
        }
    }

    /**
     * A commit from the mailbox never puts a copy made earlier in place of the one here, which may
     * have come from the computer or the mailbox: after a computer's clock ran ahead and was set
     * right, the copy made while it was ahead stays until a later one comes.
     */
    @Test
    fun testACopyOlderThanTheOneHereIsntCommitted() {
        val store = temporaryStore()
        val id = UUID.randomUUID()
        for (answer in recipeBox) store.writeBody(answer.body.toByteArray(), sha(answer.body), id)
        store.commit(manifest(recipeBox, made = "2026-10-11T15:00:00Z"), Instant.now(), id)
        assertThrows("made earlier", IllegalArgumentException::class.java) {
            store.commit(manifest(recipeBox, made = "2026-10-11T14:00:00Z"), Instant.now(), id, direct = false)
        }
        assertEquals(AdminAPI.parseDate("2026-10-11T15:00:00Z"), store.copy(id)?.manifest?.made)
        store.commit(manifest(recipeBox, made = "2026-10-11T15:00:00Z"), Instant.now(), id, direct = false)
        store.commit(manifest(recipeBox, made = "2026-10-11T16:00:00Z"), Instant.now(), id, direct = false)
        assertEquals("a later one", AdminAPI.parseDate("2026-10-11T16:00:00Z"), store.copy(id)?.manifest?.made)
    }

    /**
     * A mailbox commit is fetched at its copy's `made`, which can be days before now: the copy
     * here, read from disk first, is checked against now, so a direct one fetched since isn't
     * taken for one from ahead of the clock, deleted, and replaced with the older copy.
     */
    @Test
    fun testAMailboxCommitChecksTheCopyHereAgainstNow() {
        val seal = KeySeal.random()
        val first = temporaryStore(seal)
        val id = UUID.randomUUID()
        val now = Instant.now()
        val direct = now - java.time.Duration.ofHours(1)
        for (answer in recipeBox) first.writeBody(answer.body.toByteArray(), sha(answer.body), id)
        first.commit(manifest(recipeBox, made = CopyManifest.formatDate(direct)), direct, id)
        val store = CopyStore(first.root, seal)
        val older = now - java.time.Duration.ofDays(2)
        assertThrows("made before the copy here", IllegalArgumentException::class.java) {
            store.commit(manifest(recipeBox, made = CopyManifest.formatDate(older)), older, id, direct = false)
        }
        assertEquals(direct.truncatedTo(java.time.temporal.ChronoUnit.SECONDS), store.copy(id)?.manifest?.made)
    }

    @Test
    fun testOldCopiesGo() {
        val store = temporaryStore()
        val id = saveCopy(recipeBox, store, fetched = Instant.now() - CopyStore.maxAge.toJavaDuration() - java.time.Duration.ofMinutes(1))
        assertNull(store.copy(id))
        assertFalse(store.directory(id).exists())
    }

    /**
     * A copy fetched while the phone's clock ran more than a day ahead isn't young once the
     * clock is set back, or it would outlive its 30 days by the difference. One just fetched
     * before the clock stepped back a little stays.
     */
    @Test
    fun testACopyFetchedAheadOfTheClockGoes() {
        val store = temporaryStore()
        val now = Instant.now()
        val stepped = saveCopy(recipeBox, store, fetched = now + java.time.Duration.ofMinutes(10))
        assertNotNull(store.copy(stepped, now))
        val ahead = saveCopy(recipeBox, store, fetched = now + java.time.Duration.ofDays(2))
        assertNull(store.stamp(ahead, now))
        assertNull(store.copy(ahead, now))
        assertFalse(store.directory(ahead).exists())
    }

    /**
     * The bodies of a fetch cut off before its commit go once they're 30 days old, as a copy
     * does: no copy says when they came, so their own files do.
     */
    @Test
    fun testBodiesWithNoCopyGoAfter30Days() {
        val store = temporaryStore()
        val id = UUID.randomUUID()
        recipeBox.take(2).forEach { store.writeBody(it.body.toByteArray(), sha(it.body), id) }
        val written = Instant.ofEpochMilli(store.directory(id).walk().maxOf { it.lastModified() })
        assertTrue("written just now", Math.abs(written.toEpochMilli() - System.currentTimeMillis()) < 60_000)
        store.warm(written + CopyStore.maxAge.toJavaDuration() - 1.hours.toJavaDuration())
        assertTrue("kept until then", store.hasBody(sha(recipeBox[0].body), id))
        store.warm(written + CopyStore.maxAge.toJavaDuration() + 1.hours.toJavaDuration())
        assertFalse(store.directory(id).exists())
    }

    /**
     * The launcher's view of a copy: read once, off the main thread, then kept as copies come and
     * go. One too old goes the next time Ovenlight comes to the front.
     */
    @Test
    fun testStampFollowsTheCopy() {
        val seal = KeySeal.random()
        val store = temporaryStore(seal)
        val id = UUID.randomUUID()
        assertNull(store.stamp(id))
        val fetched = Instant.ofEpochSecond(1_791_727_400)
        saveCopy(recipeBox, store, id, fetched)
        assertEquals(CopyStore.Stamp(Instant.ofEpochSecond(1_791_727_327), fetched, "guest:p-sam"), store.stamp(id, fetched))
        val launched = CopyStore(store.root, seal)
        val drawn = launched.stamped.value
        assertNull("nothing read before warm", launched.stamp(id, fetched))
        launched.warm(fetched)
        assertEquals("read from the copy on disk", fetched, launched.stamp(id, fetched)?.fetched)
        assertNotEquals("and tiles drawn before it draw again", drawn, launched.stamped.value)
        assertNull("too old to show", store.stamp(id, fetched + CopyStore.maxAge.toJavaDuration()))
        launched.warm(fetched + CopyStore.maxAge.toJavaDuration())
        assertFalse("and deleted", store.directory(id).exists())
        store.remove(id)
        assertNull(store.stamp(id, fetched))
    }

    /**
     * A manifest's `maxAge`, in whole seconds, sets how long its copy may show after it came: 30
     * days when it's missing or null, and 30 days at most. Any other value and it's no manifest.
     */
    @Test
    fun testMaxAgeIsTheCopysLimitUpTo30Days() {
        val rows: List<Pair<JsonElement?, Duration?>> = listOf(
            null to 30.days,
            JsonNull to 30.days,
            JsonPrimitive(1) to 1.seconds,
            JsonPrimitive(604_800) to 7.days,
            JsonPrimitive(2_592_000) to 30.days,
            JsonPrimitive(2_592_001) to 30.days,
            JsonPrimitive(1L shl 62) to 30.days,
            JsonPrimitive(0) to null,
            JsonPrimitive(-1) to null,
            JsonPrimitive(1.5) to null,
            JsonPrimitive("604800") to null,
            JsonPrimitive(true) to null,
            JsonPrimitive(BigInteger.TWO.pow(64)) to null,
        )
        for ((field, age) in rows) assertEquals("maxAge $field", age, CopyManifest.decode(manifest(recipeBox, maxAge = field))?.maxAge)
    }

    /**
     * A copy from the computer shows until its `maxAge` after it came, and from a day before, as
     * one of 30 days does, by its stamp and once read from disk. Its age deletes it.
     */
    @Test
    fun testACopyShowsForItsMaxAge() {
        val seal = KeySeal.random()
        val store = temporaryStore(seal)
        val fetched = Instant.ofEpochSecond(1_791_727_400)
        val id = saveCopy(recipeBox, store, fetched = fetched, maxAge = JsonPrimitive(3600))
        val end = fetched + 1.hours.toJavaDuration()
        assertEquals(1.hours, store.stamp(id, fetched)?.maxAge)
        assertNotNull(store.stamp(id, end.minusSeconds(1)))
        assertNull("too old to show", store.stamp(id, end))
        assertNotNull("a day behind", store.stamp(id, fetched - 1.days.toJavaDuration()))
        assertNull("more than a day behind", store.stamp(id, fetched - 1.days.toJavaDuration() - 1.seconds.toJavaDuration()))
        val launched = CopyStore(store.root, seal)
        launched.warm(end.minusSeconds(1))
        assertEquals("read from disk", 1.hours, launched.stamp(id, end.minusSeconds(1))?.maxAge)
        assertNull(launched.copy(id, end))
        assertFalse("and deleted", store.exists(id))
    }

    /** A newer copy replaces an older one with its own `maxAge`, shorter or longer, and ages by it. */
    @Test
    fun testANewerCopyReplacesTheLimit() {
        val week = JsonPrimitive(604_800)
        for ((first, second, age) in listOf(Triple(week, null, 30.days), Triple(null, week, 7.days))) {
            val seal = KeySeal.random()
            val store = temporaryStore(seal)
            val fetched = Instant.ofEpochSecond(1_791_727_400)
            val id = saveCopy(recipeBox, store, fetched = fetched, maxAge = first)
            val later = fetched + 1.hours.toJavaDuration()
            store.commit(manifest(recipeBox, maxAge = second), later, id)
            val end = later + age.toJavaDuration()
            for (reader in listOf(store, CopyStore(store.root, seal).apply { warm(later) })) {
                assertNotNull("$second after $first", reader.stamp(id, end.minusSeconds(1)))
                assertNull("$second after $first", reader.stamp(id, end))
            }
        }
    }

    /**
     * A manifest holding a number no double holds, or one JSON doesn't have, is refused as it
     * comes, keeping the copy before it, and one already on disk opens as no copy, leaving its
     * bodies, as on the iPhone, whose JSONSerialization can't write such a number back.
     */
    @Test
    fun testACopyHoldingANumberNoDoubleHoldsIsRefused() {
        val seal = KeySeal.random()
        val store = temporaryStore(seal)
        val body = recipeBox[0].body
        for (number in listOf("-1e999", "1e999", "NaN", "-Infinity")) {
            val raw = """{"version":1,"made":"2026-10-11T14:02:07Z","whoami":{"userId":"guest:p-sam","n":$number},""" +
                """"entries":[{"path":"/","status":200,"headers":{},"body":"${sha(body)}","size":${body.toByteArray().size}}]}"""
            val id = saveCopy(listOf(recipeBox[0]), store)
            assertThrows(number, IllegalArgumentException::class.java) { store.commit(raw.toByteArray(), Instant.now(), id) }
            assertNotNull("the copy before it, $number", store.copy(id))
            val folder = store.directory(id)
            val file = """{"fetched":"${CopyManifest.formatDate(Instant.now())}","manifest":$raw}"""
            File(folder, "copy.json").writeBytes(seal.seal(file.toByteArray(), "${folder.name}/copy.json"))
            assertNull(number, store.copy(id))
            store.collect(id, CopyManifest(CopyManifest.VERSION, Instant.now(), emptyList()), Instant.now())
            assertTrue(number, store.hasBody(sha(body), id))
        }
    }

    /**
     * Tiles draw from the stamp on the main thread, so it reads none of a copy's entries once
     * the seal is open, and a copy too old to show goes as the stamp finds it.
     */
    @Test
    fun testStampReadsOnlyTheDates() {
        val seal = KeySeal.random()
        val store = temporaryStore(seal)
        val id = UUID.randomUUID()
        val folder = store.directory(id).apply { mkdirs() }
        val file = """{"fetched":"2026-10-11T14:05:00Z","manifest":{"version":1,"made":"2026-10-11T14:02:07.5Z","entries":"unread"}}"""
        File(folder, "copy.json").writeBytes(seal.seal(file.toByteArray(), "${folder.name}/copy.json"))
        val fetched = AdminAPI.parseDate("2026-10-11T14:05:00Z")!!
        store.warm(fetched)
        assertEquals(CopyStore.Stamp(AdminAPI.parseDate("2026-10-11T14:02:07.5Z")!!, fetched, null), store.stamp(id, fetched))
        assertNull("too old to show", CopyStore(store.root, seal).apply { warm(fetched + CopyStore.maxAge.toJavaDuration()) }.stamp(id))
        assertFalse("and deleted", folder.exists())
    }

    /** A version written 1.0 is the same version to the stamp as to the copy, so the copy reads as one after a relaunch too. */
    @Test
    fun testTheStampReadsTheVersionAsTheCopyDoes() {
        val seal = KeySeal.random()
        val store = temporaryStore(seal)
        val id = UUID.randomUUID()
        for (answer in recipeBox) store.writeBody(answer.body.toByteArray(), sha(answer.body), id)
        store.commit(manifest(recipeBox).decodeToString().replace("\"version\":1,", "\"version\":1.0,").toByteArray(), Instant.now(), id)
        assertNotNull(store.copy(id))
        assertNotNull("after a relaunch", CopyStore(store.root, seal).readStamp(id))
    }

    /** The sweep at a later launch keeps the stores still in use. */
    @Test
    fun testSweepKeepsTheStoresStillInUse() {
        val seal = KeySeal.random()
        val made = temporaryStore(seal)
        val kept = saveCopy(recipeBox, made)
        val gone = saveCopy(recipeBox, made)
        val store = CopyStore(made.root, seal)
        store.sweep(setOf(kept))
        assertNotNull(store.copy(kept))
        assertNull(store.copy(gone))
        assertNull("whom its computer took the phone for outlived the store", store.person(gone))
        assertEquals("whom its computer took the phone for, read again", "guest:p-sam", store.person(kept))
        store.remove(kept)
        assertNull(store.copy(kept))
        assertEquals("whom its computer took the phone for went with the copy", "guest:p-sam", store.person(kept))
    }

    /** The launch sweep never cuts off a whoami's record mid-write, and a write a crash left half done still goes. */
    @Test
    fun testTheSweepNeverCutsOffAWhoamisRecord() {
        val store = temporaryStore()
        val id = saveCopy(recipeBox, store)
        val record = File(store.root.parentFile, "people/${id.toString().uppercase()}")
        val leftover = File(record.parentFile, "${record.name}.${UUID.randomUUID()}.new").apply { writeText("guest:p-annie") }
        val sweeping = AtomicBoolean(true)
        val sweeper = thread { while (sweeping.get()) store.sweep(setOf(id)) }
        try {
            repeat(2_000) { n ->
                val person = if (n % 2 == 0) "guest:p-annie" else "guest:p-sam"
                store.see(person, id)
                assertEquals("the move to $person was lost", person, record.readText())
            }
        } finally {
            sweeping.set(false)
            sweeper.join()
        }
        assertFalse(leftover.exists())
    }

    /** A whoami that says the phone is another person's closes the copy here even when its record can't be written, as on a full disk. */
    @Test
    fun testAMoveWhoseRecordCantBeWrittenStillClosesTheCopy() {
        val store = temporaryStore()
        val id = saveCopy(recipeBox, store)
        val people = File(store.root.parentFile, "people")
        people.setWritable(false)
        try {
            assertTrue(store.see("guest:p-annie", id))
            assertNull(store.copy(id))
        } finally {
            people.setWritable(true)
        }
    }

    /** Each look asks whom a copy's computer takes the phone for on the main thread, so it reads no file once warm has. */
    @Test
    fun testALookReadsNoRecordOnceWarmHasReadIt() {
        val seal = KeySeal.random()
        val made = temporaryStore(seal)
        val id = saveCopy(recipeBox, made)
        val launched = CopyStore(made.root, seal).apply { warm() }
        File(made.root.parentFile, "people/${id.toString().uppercase()}").delete()
        assertEquals("held since warm read it", "guest:p-sam", launched.person(id))
    }

    /**
     * The first copy's create-only write isn't atomic: a phone killed right after it can come back
     * with an empty record, which is none, not a person no copy is built for.
     */
    @Test
    fun testAnEmptyRecordCountsAsNone() {
        val seal = KeySeal.random()
        val killed = temporaryStore(seal)
        val id = saveCopy(recipeBox, killed)
        File(killed.root.parentFile, "people/${id.toString().uppercase()}").writeBytes(ByteArray(0))
        val store = CopyStore(killed.root, seal)
        assertNull(store.person(id))
        assertNotNull("the copy opens", store.copy(id))
        val later = "2026-10-11T15:00:00Z"
        store.commit(manifest(recipeBox, made = later), Instant.now(), id, direct = false)
        assertEquals("a copy for its person is taken", AdminAPI.parseDate(later), store.copy(id)?.manifest?.made)
        assertNull("the record stays empty until a whoami says", store.person(id))
    }

    /**
     * A copy whose whoami's `userId` is empty names no one, as whoami reads no one: the first copy
     * into a store leaves it no one's, read again too, so the next copy names its person and
     * another person's is refused after it. Taken for a person, `""` would spend the record's
     * create-only write on no one: the next copy couldn't name Sam, and Annie's would come in over his.
     */
    @Test
    fun testACopyWithAnEmptyUserIdNamesNoOne() {
        val seal = KeySeal.random()
        val store = temporaryStore(seal)
        val id = UUID.randomUUID()
        recipeBox.forEach { store.writeBody(it.body.toByteArray(), sha(it.body), id) }
        store.commit(manifest(recipeBox, person = ""), Instant.now(), id)
        assertNull(store.person(id))
        val relaunched = CopyStore(store.root, seal).readStamp(id)
        assertNotNull(relaunched)
        assertNull("read again, the copy is someone's", relaunched?.person)
        store.commit(manifest(recipeBox, made = "2026-10-11T15:00:00Z"), Instant.now(), id)
        assertEquals("the copy naming no one took the record", "guest:p-sam", store.person(id))
        assertThrows("Annie's copy came in over Sam's", IllegalArgumentException::class.java) {
            store.commit(manifest(recipeBox, made = "2026-10-11T16:00:00Z", person = "guest:p-annie"), Instant.now(), id)
        }
    }

    /**
     * A store made since launch outlives the sweep, which can run while a starter copy is filled
     * and before its app names the store; the sweep at the next launch takes it.
     */
    @Test
    fun testSweepLeavesAStoreMadeSinceLaunch() {
        val seal = KeySeal.random()
        val store = temporaryStore(seal)
        val id = UUID.randomUUID()
        val bodies = recipeBox.map { it.body }
        store.writeBody(bodies.first().toByteArray(), sha(bodies.first()), id)
        store.sweep(emptySet())
        bodies.drop(1).forEach { store.writeBody(it.toByteArray(), sha(it), id) }
        store.commit(manifest(recipeBox), Instant.now(), id)
        store.sweep(emptySet())
        assertNotNull(store.copy(id))
        CopyStore(store.root, seal).sweep(emptySet())
        assertNull(store.copy(id))
    }

    /**
     * Android only: a body swapped for another reads as missing, and a copy file sealed under
     * another key, or in another's place, reads as no copy and takes its store with it.
     */
    @Test
    fun testASealedCopyOpensOnlyWithItsKey() {
        val seal = KeySeal.random()
        val store = temporaryStore(seal)
        val id = saveCopy(recipeBox, store)
        // Each file is sealed under its own name: one moved into another's place doesn't open.
        val copy = store.copy(id)!!
        val css = copy.manifest.entries[1]
        val page = copy.manifest.entries[0]
        File(store.directory(id), css.body).copyTo(File(store.directory(id), page.body), overwrite = true)
        assertNull("a body in another's place", store.copy(id)!!.body(page))
        File(store.directory(id), css.body).copyTo(File(store.directory(id), "copy.json"), overwrite = true)
        assertNull("a body in the manifest's place", CopyStore(store.root, seal).copy(id))
        assertFalse(store.directory(id).exists())
        val opened = saveCopy(recipeBox, store)
        assertNull("another key", CopyStore(store.root, KeySeal.random()).copy(opened))
        assertFalse(store.directory(opened).exists())
        val warmed = saveCopy(recipeBox, store)
        assertNull("another key, at launch", CopyStore(store.root, KeySeal.random()).apply { warm() }.stamp(warmed))
        assertFalse(store.directory(warmed).exists())
    }

    /**
     * Android only: reads never delete. A copy the key refuses, as a locked phone's or a broken
     * key, reads as none, and its files stay until the key opens them again or a seal replaces it.
     */
    @Test
    fun testARefusedReadDeletesNothing() {
        class Switch(key: SecretKey) : KeySeal(key) {
            var refusing = false

            override fun open(sealed: ByteArray, name: String): ByteArray = if (refusing) throw InvalidKeyException() else super.open(sealed, name)
        }
        val seal = Switch(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())
        val store = temporaryStore(seal)
        val id = saveCopy(recipeBox, store)
        val copy = store.copy(id)!!
        seal.refusing = true
        assertNull("no copy for now", CopyStore(store.root, seal).copy(id))
        assertNull("nor a body", copy.body(copy.manifest.entries[0]))
        val refused = CopyStore(store.root, seal).apply { warm() }
        assertNull(refused.stamp(id))
        assertTrue("nothing deleted", store.exists(id) && recipeBox.all { store.hasBody(sha(it.body), id) })
        seal.refusing = false
        assertNull("none until it's opened or committed", refused.stamp(id))
        assertNotNull(refused.copy(id))
        assertNotNull(refused.stamp(id))
        assertNotNull("back once the key opens it", CopyStore(store.root, seal).copy(id))
    }

    /**
     * Android only: a seal refused for the lock, or with Keystore's word that the refusal may
     * pass, fails, and leaves every copy and the key as they were. Keystore says it's the lock
     * itself while keyguard says unlocked, as some phones do after a face unlock.
     */
    @Test
    fun testASealRefusedForNowDeletesNothing() {
        class Locked(key: SecretKey) : KeySeal(key) {
            var locked = false
            var refusal: InvalidKeyException? = null

            override val isLocked: Boolean get() = locked

            override fun seal(plain: ByteArray, name: String): ByteArray = refusal?.let { throw it } ?: super.seal(plain, name)
        }
        val seal = Locked(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())
        val store = temporaryStore(seal)
        val kept = saveCopy(recipeBox, store)
        seal.locked = true
        seal.refusal = InvalidKeyException()
        assertThrows(InvalidKeyException::class.java) { store.writeBody("soup".toByteArray(), sha("soup"), UUID.randomUUID()) }
        seal.locked = false
        seal.refusal = UserNotAuthenticatedException()
        assertThrows(UserNotAuthenticatedException::class.java) { store.writeBody("soup".toByteArray(), sha("soup"), UUID.randomUUID()) }
        seal.refusal = passingRefusal()
        assertThrows(InvalidKeyException::class.java) { store.writeBody("soup".toByteArray(), sha("soup"), UUID.randomUUID()) }
        seal.refusal = null
        assertNotNull("the copy, under the same key", store.copy(kept))
    }

    /**
     * Android only: a seal refused twice while the phone is unlocked means the key is broken, as
     * KeyMint's INVALID_KEY_BLOB arrives as a plain InvalidKeyException. Every copy goes, so no
     * body stays that a fetch would count as here, and the seal goes on under a new key. One
     * refusal that passes the second time is no broken key.
     */
    @Test
    fun testABrokenKeyGivesWayToANewOne() {
        class Broken(key: SecretKey) : KeySeal(key) {
            var refusals = 0

            override fun seal(plain: ByteArray, name: String): ByteArray {
                if (refusals > 0) {
                    refusals--
                    throw InvalidKeyException()
                }
                return super.seal(plain, name)
            }
        }
        val seal = Broken(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())
        val store = temporaryStore(seal)
        val kept = saveCopy(recipeBox, store)
        val id = UUID.randomUUID()
        val body = recipeBox[1].body
        store.writeBody(body.toByteArray(), sha(body), id)
        seal.refusals = 1
        store.writeBody(recipeBox[0].body.toByteArray(), sha(recipeBox[0].body), id)
        assertTrue("refused once", store.hasBody(sha(body), id) && store.copy(kept) != null)
        seal.refusals = 2
        store.writeBody(recipeBox[2].body.toByteArray(), sha(recipeBox[2].body), id)
        assertFalse("the bodies sealed before go", store.hasBody(sha(body), id) || store.hasBody(sha(recipeBox[0].body), id))
        assertFalse("and every copy", store.exists(kept) || store.directory(kept).exists())
        assertTrue("the body sealed under the new key stays", store.hasBody(sha(recipeBox[2].body), id))
        saveCopy(recipeBox, store, id)
        val copy = store.copy(id)!!
        assertEquals(recipeBox[2].body, copy.body(copy.manifest.entries[2])?.decodeToString())
    }

    /**
     * Android only: below 13, where Keystore can't say a refusal may pass, a key refused in one
     * launch keeps every copy, and is replaced once a later launch is refused too, unless the
     * key worked in between. A key that's missing is made at once, as for the first copy.
     */
    @Test
    @Config(sdk = [30])
    fun testOneLaunchsRefusalsBelowAndroid13KeepTheCopies() {
        val seal = Refusing(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())
        val root = File(Files.createTempDirectory("copies").toFile().also(roots::add), "copies")
        val first = CopyStore(root, seal, launch = "first")
        val kept = saveCopy(recipeBox, first)
        val id = UUID.randomUUID()
        val body = recipeBox[0].body
        seal.refusals = 4
        repeat(2) { assertThrows(InvalidKeyException::class.java) { first.writeBody(body.toByteArray(), sha(body), id) } }
        assertNotNull("one launch's refusals keep the copy", first.copy(kept))

        first.writeBody(body.toByteArray(), sha(body), id)
        val second = CopyStore(root, seal, launch = "second")
        seal.refusals = 2
        assertThrows("the key worked since, so this launch's refusal is the first", InvalidKeyException::class.java) {
            second.writeBody(recipeBox[1].body.toByteArray(), sha(recipeBox[1].body), id)
        }
        assertTrue(second.exists(kept))

        val third = CopyStore(root, seal, launch = "third")
        seal.refusals = 2
        third.writeBody(recipeBox[1].body.toByteArray(), sha(recipeBox[1].body), id)
        assertFalse("refused in a later launch too, the key gives way", third.exists(kept) || third.hasBody(sha(body), id))
        assertTrue(third.hasBody(sha(recipeBox[1].body), id))

        seal.refusal = { MissingKeyException() }
        seal.refusals = 2
        third.writeBody(recipeBox[2].body.toByteArray(), sha(recipeBox[2].body), UUID.randomUUID())
        assertFalse("a missing key is made in the same launch", third.hasBody(sha(recipeBox[1].body), id))
    }

    /** An open of a copy or one of its bodies is the key working, as a seal is: two passing faults in launches apart, with opens between, drop nothing. */
    @Test
    @Config(sdk = [30])
    fun testAnOpenSinceARefusalKeepsTheKeyBelowAndroid13() {
        for (viaBody in listOf(false, true)) {
            val seal = Refusing(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())
            val root = File(Files.createTempDirectory("copies").toFile().also(roots::add), "copies")
            val first = CopyStore(root, seal, launch = "first")
            val kept = saveCopy(recipeBox, first)
            val body = recipeBox[0].body
            // Read before the refusal, so only the body's own open can clear its marker.
            val copy = first.copy(kept)!!
            seal.refusals = 2
            assertThrows(InvalidKeyException::class.java) { first.writeBody(body.toByteArray(), sha(body), UUID.randomUUID()) }

            val second = CopyStore(root, seal, launch = "second")
            if (viaBody) assertNotNull(copy.body(copy.manifest.entries[0])) else second.warm()
            seal.refusals = 2
            assertThrows(InvalidKeyException::class.java) { second.writeBody(body.toByteArray(), sha(body), UUID.randomUUID()) }
            assertTrue("viaBody=$viaBody: the second launch's refusal is the first since the key worked", second.exists(kept))
            assertNotNull("viaBody=$viaBody", second.copy(kept))
        }
    }

    /** Clear App Data's record for the new store is a store made since launch, so a sweep from before the app names it keeps it. */
    @Test
    fun testACarriedPersonRecordOutlivesASweepFromBeforeItsApp() {
        val store = temporaryStore()
        val old = UUID.randomUUID()
        val new = UUID.randomUUID()
        store.see("guest:p-annie", old)
        store.carryPerson(old, new)
        store.sweep(setOf(old))
        assertEquals("guest:p-annie", store.person(new))
    }

    /**
     * Android only: from Android 15 the phone's key works only while the phone is unlocked, and
     * a refusal while keyguard says locked is the lock's. Below 15, where Android advises against
     * that limit, the key has none, so keyguard says nothing about a refusal.
     */
    @Test
    @Config(sdk = [35])
    fun testTheKeyWorksOnlyUnlockedFromAndroid15() {
        StandInKeystore().use { assertKeyUnlockedOnly(true, it) }
    }

    /**
     * Android only: the same, on Android 14. A key keeps its limits through an update to 15, so
     * there the key made on 14 counts as none: its copies read as none, and the first launch
     * after the update deletes them and the key, for one that works only unlocked.
     */
    @Test
    @Config(sdk = [34])
    fun testTheKeyHasNoLockLimitBeforeAndroid15() = StandInKeystore().use { keystore ->
        val keyguard = assertKeyUnlockedOnly(false, keystore)
        shadowOf(keyguard).setIsDeviceLocked(false)
        val store = temporaryStore(KeystoreSeal(keyguard))
        val id = saveCopy(recipeBox, store)
        assertNotNull(store.copy(id))
        store.warm()
        assertTrue("before the update, the launch keeps it", store.exists(id))
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 35)
        val updated = CopyStore(store.root, KeystoreSeal(keyguard))
        assertNull("no copy after the update", updated.copy(id))
        assertTrue("a read deletes nothing", updated.exists(id))
        assertNull(updated.apply { warm() }.stamp(id))
        assertFalse("the launch deletes the copy sealed under the old key", updated.directory(id).exists())
        assertTrue("for a key that works only unlocked", keystore.specs.last().isUnlockedDeviceRequired)
        assertEquals("and the old key goes", setOf(keystore.specs.last().keystoreAlias), keystore.byAlias.keys)
        val made = keystore.specs.size
        val looks = keystore.aliasLooks
        updated.writeBody("soup".toByteArray(), sha("soup"), UUID.randomUUID())
        updated.warm()
        assertEquals("the next seal and return to the front keep it", made, keystore.specs.size)
        assertEquals("and the return asks Keystore for no old key: only an update leaves one, and it starts Ovenlight anew", looks, keystore.aliasLooks)
    }

    /** Makes the phone's key with [keystore] in Android Keystore's place, and returns the keyguard, locked. */
    private fun assertKeyUnlockedOnly(expected: Boolean, keystore: StandInKeystore): KeyguardManager {
        val keyguard = ApplicationProvider.getApplicationContext<Context>().getSystemService(KeyguardManager::class.java)
        shadowOf(keyguard).setIsDeviceLocked(true)
        val seal = KeystoreSeal(keyguard)
        seal.newKey()
        assertEquals("unlocked only", expected, keystore.specs.single().isUnlockedDeviceRequired)
        assertEquals("locked, for the seal", expected, seal.isLocked)
        return keyguard
    }

    /** Android only: a body sealed for one store doesn't open in another's place. */
    @Test
    fun testABodyOpensOnlyInItsOwnStore() {
        val store = temporaryStore()
        val (one, other) = saveCopy(recipeBox, store) to saveCopy(recipeBox, store)
        val css = store.copy(one)!!.manifest.entries[1]
        assertNotNull(store.copy(other)!!.body(css))
        File(store.directory(one), css.body).copyTo(File(store.directory(other), css.body), overwrite = true)
        assertNull(store.copy(other)!!.body(css))
    }

    /** Android only: a copy that doesn't open where it is goes, bodies and all, so the next fetch brings every body again. */
    @Test
    fun testACopyThatFailsItsTagGoesWhole() {
        val store = temporaryStore()
        val (one, other) = saveCopy(recipeBox, store) to UUID.randomUUID()
        store.directory(one).copyRecursively(store.directory(other))
        assertNull(store.copy(other))
        assertFalse("its bodies went with it", store.directory(other).exists())
        assertEquals(CopyFetcher.Outcome.Updated, refresh(Stub().apply { serve(recipeBox) }, store, other))
        val copy = store.copy(other)!!
        assertEquals(recipeBox[0].body, copy.body(copy.manifest.entries[0])?.decodeToString())
    }

    /** Android only: a copy file that fails its tag is deleted only while it's the one on disk, never one a commit put in place since. */
    @Test
    fun testABadCopyFileNeverTakesOneCommittedSince() {
        lateinit var store: CopyStore
        val id = UUID.randomUUID()
        var committed = false
        val seal = object : KeySeal(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()) {
            // The fetch lands between reading the bad file and deleting it.
            override fun open(sealed: ByteArray, name: String): ByteArray {
                if (name.endsWith("/copy.json") && !committed) {
                    committed = true
                    store.commit(manifest(recipeBox), Instant.now(), id)
                }
                return super.open(sealed, name)
            }
        }
        store = temporaryStore(seal)
        for (answer in recipeBox) store.writeBody(answer.body.toByteArray(), sha(answer.body), id)
        File(store.directory(id), "copy.json").writeBytes(ByteArray(64))
        assertNull("the bad file read as no copy", store.copy(id))
        val copy = store.copy(id)
        assertNotNull("and the commit since was kept", copy)
        assertEquals(recipeBox[0].body, copy!!.body(copy.manifest.entries[0])?.decodeToString())
    }

    // The fetch

    /** Answers every request from a table, keyed by path, as the connector would. */
    private class Stub {
        val answers = mutableMapOf<String, FetchResponse>()
        val caps = mutableMapOf<String, Long?>()

        val send: Send = { request ->
            val path = request.url.encodedPath
            caps[path] = request.tag(CopyFetcher.Cap::class.java)?.bytes
            answers[path] ?: FetchResponse(404)
        }

        fun serve(answers: List<Answer>, person: String = "guest:p-sam") {
            this.answers.clear()
            this.answers["/__ovenlight/copy"] = FetchResponse(200, manifest(answers, person = person))
            for (answer in answers) this.answers["/__ovenlight/copy/" + sha(answer.body)] = FetchResponse(200, answer.body.toByteArray())
        }
    }

    private fun refresh(stub: Stub, store: CopyStore, id: UUID, start: String = "/") = runBlocking { CopyFetcher.refresh(appHost, start, id, stub.send, store) }

    @Test
    fun testBringsTheCopyAndChecksEachBody() {
        val store = temporaryStore()
        val id = UUID.randomUUID()
        val stub = Stub().apply { serve(recipeBox) }
        assertEquals(CopyFetcher.Outcome.Updated, refresh(stub, store, id))
        assertEquals(recipeBox.size, store.copy(id)?.manifest?.entries?.size)
        // Each read up to its own size, the manifest up to a copy's largest body.
        assertEquals(CopyManifest.MAX_BODY, stub.caps["/__ovenlight/copy"])
        assertEquals(recipeBox[1].body.length.toLong(), stub.caps["/__ovenlight/copy/" + sha(recipeBox[1].body)])

        // A body that isn't what its hash names leaves the copy as it was.
        val changed = recipeBox.map { Answer(it.path, it.status, it.headers, it.body + " (new)") }
        stub.serve(changed)
        stub.answers["/__ovenlight/copy/" + sha(changed[1].body)] = FetchResponse(200, "tampered".toByteArray())
        assertEquals(CopyFetcher.Outcome.Failed, refresh(stub, store, id))
        val kept = store.copy(id)!!
        assertEquals(recipeBox[0].body, kept.body(kept.manifest.entries[0])?.decodeToString())
    }

    /**
     * A copy without its start page, `/` or elsewhere, is never shown, and the one here goes, as
     * the connector's 404 `not_found` takes it, when the copy is for the person this phone is at
     * its computer, as only theirs would replace it. The next copy with the page comes in.
     */
    @Test
    fun testACopyWithoutItsStartPageDeletesTheOneHere() {
        val store = temporaryStore()
        for (start in listOf("/", "/style.css")) {
            val id = saveCopy(recipeBox, store)
            val stub = Stub().apply { serve(recipeBox.filter { it.path != start }, person = "guest:p-annie") }
            assertEquals(start, CopyFetcher.Outcome.Failed, refresh(stub, store, id, start))
            assertEquals("another person's copy took the one here ($start)", recipeBox.size, store.copy(id)?.manifest?.entries?.size)
            stub.serve(recipeBox.filter { it.path != start })
            assertEquals(start, CopyFetcher.Outcome.Removed, refresh(stub, store, id, start))
            assertNull(start, store.copy(id))
            stub.serve(recipeBox)
            assertEquals(start, CopyFetcher.Outcome.Updated, refresh(stub, store, id, start))
        }
    }

    /**
     * A copy whose missing bodies would leave less free than a download must fails as any failed
     * fetch does, before asking for a body, and the copy here stays. One without its start page
     * still deletes the copy here: the room check never keeps a copy that goes.
     */
    @Test
    fun testACopyThatWouldFillTheDiskFailsAndAStartlessOneStillDeletes() {
        val store = temporaryStore().apply { freeBytes = { PageDownloads.FREE_SPACE_FLOOR } }
        val id = saveCopy(recipeBox, store)
        val stub = Stub().apply { serve(recipeBox.map { Answer(it.path, it.status, it.headers, it.body + " (new)") }) }
        assertEquals(CopyFetcher.Outcome.Failed, refresh(stub, store, id))
        assertEquals(recipeBox.size, store.copy(id)?.manifest?.entries?.size)
        assertEquals("a body was asked for", setOf("/__ovenlight/copy"), stub.caps.keys)
        stub.serve(recipeBox.filter { it.path != "/" })
        assertEquals(CopyFetcher.Outcome.Removed, refresh(stub, store, id))
        assertNull(store.copy(id))
    }

    /** Only the connector's own 404 says there's no copy: any other 404 deletes nothing. */
    @Test
    fun testOnlyTheConnectorsNotFoundDeletes() {
        val store = temporaryStore()
        val id = saveCopy(recipeBox, store)
        val stub = Stub()
        stub.answers["/__ovenlight/copy"] = FetchResponse(404, "Not Found".toByteArray())
        assertEquals(CopyFetcher.Outcome.Failed, refresh(stub, store, id))
        assertNotNull(store.copy(id))
        stub.answers["/__ovenlight/copy"] = FetchResponse(404, """{"error":"none","code":"not_found"}""".toByteArray(), mapOf("Ovenlight-Error" to "not_found"))
        assertEquals(CopyFetcher.Outcome.Removed, refresh(stub, store, id))
        assertNull(store.copy(id))
    }

    /**
     * A fetch that fails leaves at most its own copy's bodies beside the copy here, for its
     * retry: those of one that failed before, of a copy since changed, go, as Mailbox.stage
     * keeps only its own.
     */
    @Test
    fun testFailedFetchesLeaveOnlyTheLastOnesBodies() {
        for (committed in listOf(true, false)) {
            val store = temporaryStore()
            val id = UUID.randomUUID()
            val stub = Stub()
            if (committed) {
                stub.serve(recipeBox)
                assertEquals(CopyFetcher.Outcome.Updated, refresh(stub, store, id))
            }
            val tries = (1..3).map { n ->
                val changed = recipeBox.map { Answer(it.path, it.status, it.headers, it.body + " ($n)") }
                stub.serve(changed)
                // The last body never comes, as over a connection that drops.
                stub.answers.remove("/__ovenlight/copy/" + sha(changed[3].body))
                assertEquals(CopyFetcher.Outcome.Failed, refresh(stub, store, id))
                changed
            }
            for (earlier in tries.dropLast(1)) {
                for (answer in earlier) assertFalse("an earlier failed fetch's body stayed (committed: $committed)", store.hasBody(sha(answer.body), id))
            }
            assertTrue("the last fetch's bodies stay for its retry", store.hasBody(sha(tries.last()[0].body), id))
            if (committed) assertEquals(recipeBox.size, store.copy(id)?.manifest?.entries?.size)
        }
    }

    /**
     * A copy past its age that a fetch keeps goes whole once the fetch fails, with no warm after:
     * a run of background fetches that fail never waits for Ovenlight to come to the front.
     */
    @Test
    fun testAnAgedCopyGoesWhenAFailedFetchEnds() {
        val (store, id, changed) = agedCopyAndNewer()
        val stub = Stub().apply { serve(changed) }
        stub.answers.remove("/__ovenlight/copy/" + sha(changed[3].body))
        assertEquals(CopyFetcher.Outcome.Failed, refresh(stub, store, id))
        assertFalse("kept past its age", store.directory(id).exists())
    }

    /** The same for a fetch cut short, as when a background run's time is up. */
    @Test
    fun testAnAgedCopyGoesWhenACancelledFetchEnds() = runTest {
        val (store, id, changed) = agedCopyAndNewer()
        val stub = Stub().apply { serve(changed) }
        val hanging = "/__ovenlight/copy/" + sha(changed[3].body)
        var cutShort = false
        val send: Send = { request ->
            if (request.url.encodedPath == hanging) {
                try {
                    awaitCancellation()
                } finally {
                    cutShort = true
                }
            } else {
                stub.send(request)
            }
        }
        withTimeoutOrNull(1.seconds) { CopyFetcher.refresh(appHost, "/", id, send, store) }
        assertTrue("never cut short", cutShort)
        assertFalse("kept past its age", store.directory(id).exists())
    }

    /** A copy here past its age, in a store not read yet as at a background launch, and a newer copy to fetch. */
    private fun agedCopyAndNewer(): Triple<CopyStore, UUID, List<Answer>> {
        val seal = KeySeal.random()
        val store = temporaryStore(seal)
        val id = saveCopy(recipeBox, store, fetched = Instant.now() - CopyStore.maxAge.toJavaDuration() - java.time.Duration.ofMinutes(1))
        return Triple(CopyStore(store.root, seal), id, recipeBox.map { Answer(it.path, it.status, it.headers, it.body + " (new)") })
    }

    /**
     * A mailbox copy counts from when it was made, not from when its files were written. One read
     * aged while a fetch keeps it is known as aged, and goes when that fetch ends.
     */
    @Test
    fun testAnAgedCopyReadDuringAFetchGoesAfterIt() = runBlocking {
        val seal = KeySeal.random()
        val store = temporaryStore(seal)
        val id = UUID.randomUUID()
        val now = Instant.ofEpochSecond(Instant.now().epochSecond)
        val made = now - CopyStore.maxAge.toJavaDuration() - java.time.Duration.ofDays(1)
        for (answer in recipeBox) store.writeBody(answer.body.toByteArray(), sha(answer.body), id)
        store.commit(manifest(recipeBox, made = CopyManifest.formatDate(made)), made, id, direct = false, now = now)
        val later = CopyStore(store.root, seal)
        later.fetching(id, now) {
            assertNull("too old to show", later.readStamp(id, now))
            assertTrue("known as aged", later.hasAged(id, now))
        }
        assertFalse("kept by its file times", later.exists(id))
        assertFalse("and its bodies", later.directory(id).exists())
    }

    /**
     * A fetch end judges by the clock its fetch took. A copy a later fetch committed meanwhile,
     * fetched after it, stays, as for a fetch suspended for days.
     */
    @Test
    fun testAFetchEndLeavesACopyALaterFetchCommitted() = runBlocking {
        val store = temporaryStore()
        val id = UUID.randomUUID()
        val now = Instant.ofEpochSecond(Instant.now().epochSecond)
        val later = now + java.time.Duration.ofDays(2)
        store.fetching(id, now) {
            store.fetching(id, later) { saveCopy(recipeBox, store, id, fetched = later) }
        }
        assertNotNull("taken by the earlier fetch's end", store.stamp(id, later))
        assertTrue("and its bodies", store.hasBody(sha(recipeBox[0].body), id))
    }

    // What a copy answers

    private fun responder(answers: List<Answer> = recipeBox): CopyResponder {
        val store = temporaryStore()
        val copy = store.copy(saveCopy(answers, store))!!
        return CopyResponder(appHost, "Recipe Box", "/", copy)
    }

    private fun request(target: String, headers: Map<String, String> = emptyMap(), method: String = "GET", mainFrame: Boolean = false) =
        CopyRequest(method, "https://$appHost$target", headers, mainFrame)

    @Test
    fun testReadsComeFromTheCopy() {
        val r = responder()
        val page = r.reply(request("/api/recipes?sort=new"))
        assertEquals(200, page.status)
        assertEquals("""[{"name":"Soup"}]""", page.text)
        assertEquals("default-src 'self'", page.header("Content-Security-Policy"))
        assertEquals("no-store", page.header("Cache-Control"))
        assertEquals("2026-10-11T14:02:07Z", page.header("Ovenlight-Copy"))
        val head = r.reply(request("/", method = "HEAD"))
        assertEquals(200, head.status)
        assertTrue("a HEAD gets no body", head.body.isEmpty())
        // A held redirect: a page goes on with location.replace, which WebView takes where it
        // takes no 3xx, and a script's request is followed inside the copy.
        val redirect = r.reply(request("/old", mainFrame = true))
        assertEquals(200, redirect.status)
        assertTrue(redirect.text, redirect.text.contains("""location.replace("/")"""))
        val followed = r.reply(request("/old"))
        assertEquals(200, followed.status)
        assertEquals(recipeBox[0].body, followed.text)
    }

    @Test
    fun testWritesAndConnectionsAreRefused() {
        val r = responder()
        for (method in listOf("POST", "PUT", "PATCH", "DELETE")) {
            val reply = r.reply(request("/api/recipes", method = method))
            assertEquals(method, 503, reply.status)
            assertEquals("read_only", reply.header("Ovenlight-Error"))
        }
        val socket = r.reply(request("/ws", mapOf("upgrade" to "websocket")))
        assertEquals(503, socket.status)
        assertEquals("unavailable", socket.header("Ovenlight-Error"))
        // A script reads why. A plain form gets no page, so the person stays on theirs.
        val fetched = r.reply(request("/api/recipes", mapOf("accept" to "application/json"), method = "POST"))
        assertTrue(fetched.text.contains("Recipe Box, which doesn’t save changes. Make them once Recipe Box is live again"))
        val form = r.reply(request("/recipes", mapOf("accept" to "text/html"), method = "POST", mainFrame = true))
        assertEquals(204, form.status)
        assertEquals("read_only", form.header("Ovenlight-Error"))
        assertTrue(form.body.isEmpty())
        // A script that asks for HTML, as Turbo and Inertia do, still sees its write fail.
        val turbo = r.reply(request("/recipes", mapOf("accept" to "text/vnd.turbo-stream.html, text/html"), method = "POST"))
        assertEquals(503, turbo.status)
        assertEquals("read_only", turbo.header("Ovenlight-Error"))
        // Android only: as the copy leaves, a script's request gets the same answer, with no "Not saved".
        var refusals = 0
        val leaving = CopyServer(r) { refusals += 1 }.apply { leaving = true }.answer(CopyRequest("POST", "https://$appHost/api/recipes"))!!
        assertEquals(503, leaving.status)
        assertEquals("read_only", leaving.header("Ovenlight-Error"))
        assertEquals("2026-10-11T14:02:07Z", leaving.header("Ovenlight-Copy"))
        assertEquals(fetched.text, leaving.text)
        assertEquals(0, refusals)
    }

    @Test
    fun testWhoamiSaysItIsACopy() {
        val reply = responder().reply(request("/__ovenlight/whoami"))
        val whoami = json(reply.body)
        assertEquals("guest", whoami["role"]?.jsonPrimitive?.content)
        assertEquals("2026-10-11T14:02:07Z", whoami["copy"]?.jsonObject?.get("at")?.jsonPrimitive?.content)
        // By its path, as the connector answers it: a query to dodge a cache changes nothing.
        assertEquals(whoami, json(responder().reply(request("/__ovenlight/whoami?t=1729000000")).body))
        assertEquals(404, responder().reply(request("/__ovenlight/copy")).status)
    }

    @Test
    fun testWhatIsMissingSaysSo() {
        val r = responder()
        val page = r.reply(request("/recipes/42", mapOf("accept" to "text/html"), mainFrame = true))
        assertEquals(404, page.status)
        assertEquals("text/html; charset=utf-8", page.header("Content-Type"))
        assertTrue(page.text.contains("Not in the copy"))
        assertTrue(page.text.contains("This page of Recipe Box wasn’t saved on this phone. It opens once Recipe Box is live again."))
        assertTrue(page.text.contains("""<a href="/">Go to the start page</a>"""))
        val api = r.reply(request("/api/recipes?sort=old", mapOf("accept" to "application/json")))
        assertEquals(404, api.status)
        assertEquals("not_in_copy", api.header("Ovenlight-Error"))
    }

    /** The copy answers only the app's own address: anything else goes on, to the cleared route. */
    @Test
    fun testOnlyTheAppsOwnHost() {
        val server = CopyServer(responder())
        assertEquals(200, server.answer(CopyRequest("GET", "https://RECIPES.tailabc123.ts.net.:443/"))?.status)
        assertNull(server.answer(CopyRequest("GET", "https://notes.tailabc123.ts.net/")))
        assertNull(server.answer(CopyRequest("GET", "https://$appHost:8443/")))
    }

    /** While a copy shows, only the app's own address is answered; the route's fence takes the rest. */
    @Test
    fun testCopyContentRulesLetOnlyTheAppsAddressThrough() {
        val server = CopyServer(responder())
        fun served(url: String) = KeepWarm.address(url)?.let(server::serves) == true
        assertTrue(served("https://$appHost/api/recipes"))
        assertTrue(served("https://${appHost.uppercase()}:443/"))
        assertFalse("another port", served("https://$appHost:8443/api"))
        assertFalse("a socket goes nowhere", served("wss://$appHost/socket"))
        assertFalse("another tailnet name", served("https://api.tailabc123.ts.net/items"))
        assertFalse("a name that only starts like the app's", served("https://$appHost.evil.example/"))
        assertFalse("the internet", served("https://project.supabase.co/rest/v1/items"))
        assertFalse(served("http://$appHost/"))
    }

    /**
     * WebView hands over URLs as Chromium sends them, which java.net.URI may refuse, and each
     * target is what the connector records for it (Go's RequestURI, whose outputs these are).
     */
    @Test
    fun testTargetsAreWhatTheConnectorRecords() {
        fun target(request: String) = KeepWarm.address("https://$appHost$request#part")?.target
        assertEquals("/api/items?filter={%22done%22:false}|x^`", target("/api/items?filter={%22done%22:false}|x^`"))
        assertEquals("/a%7Cb%5Ec", target("/a|b^c"))
        assertEquals("/a%7Cb/c%21%27%28%29%2A", target("/a|b%2Fc!'()*"))
        assertEquals("/plain/path!$&'()*+,;=:@[]", target("/plain/path!$&'()*+,;=:@[]"))
        assertEquals("/a?", target("/a?"))
        assertEquals("/%7Bx%7D", target("/%7Bx%7D"))
        assertEquals("/caf%C3%A9?q=%C3%A9", target("/caf%C3%A9?q=%C3%A9"))
        assertEquals("/", target(""))
        // Go refuses a signed escape (400), so it's left as sent, matching nothing the connector records.
        assertEquals("/x%01%7C", target("/x%01|"))
        assertEquals("/x%+1|", target("/x%+1|"))
        assertEquals("/x%-1|", target("/x%-1|"))
        assertEquals("non-ASCII digits are no escape", "/x%\u0661\u0662|", target("/x%\u0661\u0662|"))
        val held = responder(recipeBox + Answer("/api/items?filter={%22done%22:false}", headers = mapOf("Content-Type" to "application/json"), body = "[]"))
        assertEquals("[]", CopyServer(held).answer(CopyRequest("GET", "https://$appHost/api/items?filter={%22done%22:false}"))?.text)
    }

    /** Live again, the app picks up where the person moved on to in the copy only when the copy held that page, else where the copy took over. */
    @Test
    fun testThePageAfterTheCopy() {
        val replaced = "https://$appHost/recipes/7"
        val landing = "https://$appHost/"
        val list = "https://$appHost/list"
        val logout = "https://$appHost/logout"
        fun after(replaced: String?, current: String) = AppPage.pageAfterCopy(replaced, landing, current) { it != logout }
        assertEquals("moved on to a page the copy held", list, after(replaced, list))
        assertEquals("a page the copy didn't hold", replaced, after(replaced, logout))
        assertEquals("didn't move on", replaced, after(replaced, landing))
        assertEquals("opened with nothing to replace", landing, after(null, logout))
    }

    @Test
    fun testOnlyAppsWithAConnectorOnTsNet() {
        assertTrue(KeepWarm.isAvailable(WebApp(name = "Recipe Box", startURL = URI("https://$appHost/"), discovered = true)))
        assertFalse("added by address: no connector to copy from", KeepWarm.isAvailable(WebApp(name = "Recipe Box", startURL = URI("https://$appHost/"))))
        assertFalse(KeepWarm.isAvailable(WebApp(name = "Elsewhere", startURL = URI("https://recipes.example.com/"), discovered = true)))
    }

    /** A time never wraps with AM or PM alone on the next line: every sentence, tag, menu line and dialog takes it from clockTime. */
    @Test
    fun testATimeNeverBreaksBeforeAmOrPm() {
        for (hour in 0..23) {
            val time = clockTime(java.time.LocalTime.of(hour, 12), hours24 = false)
            assertFalse(time, time.contains(' '))
            assertTrue(time, Regex("""\d{1,2}:12\u00A0[AP]M""").matches(time))
        }
        assertEquals("2:12\u00A0PM", clockTime(java.time.LocalTime.of(14, 12), hours24 = false))
    }

    @Test
    fun testTheLabelSaysWhen() {
        val now = Instant.ofEpochSecond(1_791_727_327)
        // The time as the phone's clock is set, 12 or 24 hours.
        val afternoon = now.atZone(ZoneId.systemDefault()).withHour(15).withMinute(15).toInstant()
        val evening = afternoon.plusSeconds(3_600)
        assertEquals("Saved copy from 15:15", ConnectionCopy.copyFrom(afternoon, evening, hours24 = true))
        assertEquals("Saved copy from 3:15\u00A0PM", ConnectionCopy.copyFrom(afternoon, evening, hours24 = false))
        assertEquals("the tile's menu says what a tap does", "Opens a saved copy from 3:15\u00A0PM", ConnectionCopy.opensCopy(afternoon, evening, hours24 = false))
        // The time sits in English words, so a phone set to Arabic keeps English's PM and Western digits.
        val before = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG-u-nu-arab"))
            assertEquals("Saved copy from 3:15\u00A0PM", ConnectionCopy.copyFrom(afternoon, evening, hours24 = false))
            // And an older copy's day is English in the order of the phone's region, never "8 oct.".
            java.util.Locale.setDefault(java.util.Locale.FRANCE)
            val older = ConnectionCopy.copyFrom(now.minusSeconds(3 * 86_400), now, hours24 = false)
            assertTrue(older, older.contains("Oct") && !older.contains("oct."))
        } finally {
            java.util.Locale.setDefault(before)
        }
        assertEquals("Saved 15:15", ConnectionCopy.copyTag(afternoon, evening, hours24 = true))
        assertFalse("an older copy gives its day", ConnectionCopy.copyFrom(now.minusSeconds(3 * 86_400), now, hours24 = false).contains(":"))
        assertTrue(ConnectionCopy.copyDetail("Recipe Box", "Riley", now, now, hours24 = false).startsWith("Riley’s computer can’t be reached"))
        assertTrue(ConnectionCopy.copyDetail("Recipe Box", null, now, now, hours24 = false).startsWith("Your computer"))
        assertTrue("an offline phone doesn't blame the computer", ConnectionCopy.copyDetail("Recipe Box", "Riley", now, now, hours24 = false, offline = true).startsWith("This phone is offline"))
        assertTrue(
            "a computer that answers isn't blamed either",
            ConnectionCopy.copyDetail("Recipe Box", "Riley", now, now, hours24 = false, appDown = true).startsWith("Recipe Box isn’t responding on Riley’s computer"),
        )
        assertEquals("Trying Recipe Box again…", CopyLabel.of(now, "Riley", looking = true, notSaved = false, downApp = "Recipe Box", now = now, hours24 = false).text)
        // The chrome says it in full, and its handle in short.
        val copy = CopyLabel.of(now, "Riley", looking = false, notSaved = false, now = now, hours24 = false)
        assertEquals(ConnectionCopy.copyFrom(now, now, hours24 = false), copy.text)
        assertTrue(copy.tag.startsWith("Saved "))
        assertEquals("Looking for Riley’s computer…", CopyLabel.of(now, "Riley", looking = true, notSaved = false, now = now, hours24 = false).text)
        assertEquals(ConnectionCopy.notSavedTag, CopyLabel.of(now, null, looking = false, notSaved = true, now = now, hours24 = false).tag)
        // A copy held for what the person typed offers to go live, under Looking and Not saved and over the copy's time.
        val offer = CopyLabel.of(now, "Riley", looking = false, notSaved = false, now = now, hours24 = false, spelledOut = true, goLive = "Recipe Box")
        assertEquals(CopyLabel(ConnectionCopy.canGoLive("Recipe Box"), ConnectionCopy.goLive, CopyLabel.goLiveIcon, ConnectionCopy.aboutGoLive), offer)
        assertEquals(ConnectionCopy.lookingTag, CopyLabel.of(now, "Riley", looking = true, notSaved = true, now = now, hours24 = false, goLive = "Recipe Box").tag)
        // Not saved over the offer still offers it when tapped.
        assertEquals(
            CopyLabel(ConnectionCopy.notSaved, ConnectionCopy.notSavedTag, clickLabel = ConnectionCopy.aboutGoLive),
            CopyLabel.of(now, "Riley", looking = false, notSaved = true, now = now, hours24 = false, goLive = "Recipe Box"),
        )
        val lastYear = now.minusSeconds(400L * 86_400)
        assertFalse("the handle gives an older copy's day without its year", ConnectionCopy.copyTag(lastYear, now, hours24 = false).contains(lastYear.atZone(ZoneId.systemDefault()).year.toString()))
        assertTrue("the pill gives it with its year", ConnectionCopy.copyFrom(lastYear, now, hours24 = false).contains(lastYear.atZone(ZoneId.systemDefault()).year.toString()))
    }

    /** The person's own app says how to stop keeping a copy, however it can't be reached. */
    @Test
    fun testASavedCopyOfYourOwnAppSaysHowToStopKeepingOne() {
        val now = Instant.now()
        val stop = "\n\nTo stop keeping a copy, run ovenlight publish --slug recipe-box --keep-warm off on your computer."
        assertTrue(ConnectionCopy.copyDetail("Recipe Box", null, now, now, hours24 = false, ownSlug = "recipe-box").endsWith("You can look around, but changes made here aren’t saved. Make them once it’s back.$stop"))
        assertTrue(ConnectionCopy.copyDetail("Recipe Box", null, now, now, hours24 = false, offline = true, ownSlug = "recipe-box").endsWith("you’re back online.$stop"))
        assertTrue(ConnectionCopy.copyDetail("Recipe Box", null, now, now, hours24 = false, appDown = true, ownSlug = "recipe-box").endsWith("it’s back.$stop"))
    }

    /** As the app goes live again, Live again takes the label's spot, and only while no copy's label or Can't reach is there. */
    @Test
    fun testLiveAgainShowsInTheLabelsSpot() {
        val copy = CopyLabel("Saved 9\u00A0AM", "9\u00A0AM")
        val cantReach = CopyLabel.cantReach(null, looking = false)
        assertEquals(CopyLabel.liveAgain, CopyLabel.shown(null, null, liveAgain = true))
        assertEquals("Live again", CopyLabel.liveAgain.text)
        assertEquals("Live again", CopyLabel.liveAgain.tag)
        assertNull(CopyLabel.shown(null, null, liveAgain = false))
        assertEquals(copy, CopyLabel.shown(copy, null, liveAgain = true))
        assertEquals(cantReach, CopyLabel.shown(null, cantReach, liveAgain = true))
        assertEquals(copy, CopyLabel.shown(copy, cantReach, liveAgain = true))
    }

    /** A copy from the day before says "yesterday" with its time, and one from before that its day. */
    @Test
    fun testACopyFromYesterdayNamesTheDay() {
        val now = Instant.ofEpochSecond(1_791_727_327).atZone(ZoneId.systemDefault()).withHour(8).withMinute(5).toInstant()
        val lastNight = now.atZone(ZoneId.systemDefault()).minusDays(1).withHour(21).withMinute(47).toInstant()
        assertEquals("Saved copy from yesterday, 9:47\u00A0PM", ConnectionCopy.copyFrom(lastNight, now, hours24 = false))
        assertEquals("Showing a saved copy from yesterday, 21:47", ConnectionCopy.showingCopy(lastNight, now, hours24 = true))
        assertTrue(ConnectionCopy.copyDetail("Echo Board", "Sam", lastNight, now, hours24 = false).contains("a saved copy of Echo Board from yesterday, 9:47\u00A0PM."))
        val twoDaysAgo = now.atZone(ZoneId.systemDefault()).minusDays(2).toInstant()
        assertFalse(ConnectionCopy.copyFrom(twoDaysAgo, now, hours24 = false).contains("yesterday"))
        assertFalse(ConnectionCopy.copyFrom(twoDaysAgo, now, hours24 = false).contains(":"))
    }

    // One app's session

    private lateinit var shared: CopyStore
    private val sharedSeal = KeySeal.random()

    @Before
    fun setUp() {
        shared = temporaryStore(sharedSeal)
        CopyStore.shared = shared
    }

    /**
     * The record of whom an app's computer takes the phone for outlives its copy's removal, and
     * goes with the app's data store at once, not at the next launch's sweep.
     */
    @Test
    fun testLeavingAnAppDeletesItsPersonRecord() = runTest {
        val id = saveCopy(recipeBox, shared)
        val folder = Files.createTempDirectory("leaving").toFile().also(roots::add)
        val mailbox = Mailbox("https://relay.test/", { FetchResponse(404) }, shared, MailboxLedger(File(folder, "mailbox.json")), File(folder, "staged"), FakeSealing())
        shared.remove(id)
        assertEquals("the copy's removal keeps the record", "guest:p-sam", shared.person(id))
        WebProfiles(ApplicationProvider.getApplicationContext(), discard = {}, mailbox = mailbox, forgetPush = {}).delete(id)
        assertNull("the record outlived the app's data store", shared.person(id))
    }

    /**
     * Clear App Data keeps the app and its notification key, so the computer takes this phone for
     * the same person: the record moves to the new store, and the old one goes.
     */
    @Test
    fun testClearingAnAppsDataKeepsItsPersonRecord() = runTest {
        val folder = Files.createTempDirectory("clearing").toFile().also(roots::add)
        val mailbox = Mailbox("https://relay.test/", { FetchResponse(404) }, shared, MailboxLedger(File(folder, "mailbox.json")), File(folder, "staged"), FakeSealing())
        val webData = WebProfiles(ApplicationProvider.getApplicationContext(), discard = {}, mailbox = mailbox, forgetPush = {})
        val registry = AppRegistry(File(folder, "apps"), session = { null }, webData = webData, iconPNG = { null }, scope = backgroundScope)
        val app = registry.addShared("Recipe Box", appHost, "recipes", "m1", "Riley")!!
        saveCopy(recipeBox, shared, app.dataStoreID)
        shared.see("guest:p-annie", app.dataStoreID)
        registry.clearData(app.id)
        val newID = registry.apps.first { it.id == app.id }.dataStoreID
        assertNotEquals(app.dataStoreID, newID)
        assertEquals("a mailbox copy for Sam would come in", "guest:p-annie", shared.person(newID))
        assertNull(shared.person(app.dataStoreID))
        assertFalse("the copy outlived the data it was cleared with", shared.exists(app.dataStoreID))
    }

    private val sessionApp get() = WebApp(name = "Recipe Box", startURL = URI("https://$appHost/"), discovered = true)

    /**
     * An app opened as Ovenlight starts, before it has read the copies it saved earlier (see
     * [CopyStore.warm]), as from a link while the phone is offline: opening counts no miss for
     * the copy it finds, and the owner hears of none.
     */
    @Test
    fun testOpeningFindsACopyNotReadYet() = runTest {
        val app = sessionApp
        // Saved by an earlier launch.
        val at = Instant.parse("2026-10-11T16:00:00Z")
        saveCopy(recipeBox, CopyStore(shared.root, sharedSeal), app.dataStoreID, fetched = at)
        assertNull("read already", shared.stamp(app.dataStoreID, at))
        val session = KeepWarmSession(app, { null }, this)
        assertNull("taken for no copy", session.miss(at))
        assertNotNull("not read for the tiles", shared.stamp(app.dataStoreID, at))
    }

    /** An opening where the copy would step in counts for the owner: none to show, or one older than a day. A fresh copy counts nothing. */
    @Test
    fun testAnOpeningCountsNoCopyOrAnOldOne() = runTest {
        val app = sessionApp
        val session = KeepWarmSession(app, { null }, this)
        val made = Instant.parse("2026-10-11T14:02:07Z")
        assertEquals("no copy counted nothing", CopyMisses.Kind.None, session.miss(made))
        saveCopy(recipeBox, shared, app.dataStoreID, fetched = made)
        assertNull(session.miss(made + 60.seconds.toJavaDuration()))
        assertEquals(CopyMisses.Kind.Old, session.miss(made + (CopyMisses.oldAfter + 60.seconds).toJavaDuration()))
    }

    /** An opening while the phone itself has no network counts nothing, so the page's next opening with one still counts (the page marks only a counted miss). */
    @Test
    fun testAnOpeningOnAnOfflinePhoneCountsNoMiss() = runTest {
        val app = sessionApp
        val session = KeepWarmSession(app, { null }, this)
        val made = Instant.parse("2026-10-11T14:02:07Z")
        assertNull("no copy", session.miss(made, online = false))
        saveCopy(recipeBox, shared, app.dataStoreID, fetched = made)
        val dayOn = made + (CopyMisses.oldAfter + 60.seconds).toJavaDuration()
        assertNull("an old one", session.miss(dayOn, online = false))
        assertEquals(CopyMisses.Kind.Old, session.miss(dayOn, online = true))
    }

    /** From the moment the copy starts to open, no new copy is fetched under it. */
    @Test
    fun testNoFetchStartsUnderAnOpen() = runTest {
        val app = sessionApp
        saveCopy(recipeBox, shared, app.dataStoreID)
        val session = KeepWarmSession(app, { null }, this)
        // The store's lock keeps the open reading the copy while the fetch is tried.
        val opening = holdingTheLock(shared, app.dataStoreID) {
            val opening = async { session.open(app.name) }
            testScheduler.runCurrent()
            // An hour on, when a new copy is due.
            KeepWarmSession.refreshIfDue(app, { null }, this, now = Instant.now() + 1.hours.toJavaDuration())
            assertNull("a fetch started under the copy opening", KeepWarmSession.fetches[app.dataStoreID])
            opening
        }
        assertNotNull(opening.await())
        assertTrue(session.isOpen)
        session.close()
    }

    /** Android only: while a store's data goes, no fetch starts that could bring its copy back. */
    @Test
    fun testNoFetchStartsWhileAStoreGoes() = runTest {
        val app = sessionApp
        KeepWarmSession.removing(app.dataStoreID) {
            KeepWarmSession.removing(app.dataStoreID) {}
            KeepWarmSession.refreshIfDue(app, { null }, this@runTest)
            assertNull("a fetch started under the removal, once another of the store's ended", KeepWarmSession.fetches[app.dataStoreID])
        }
        KeepWarmSession.refreshIfDue(app, { null }, this)
        assertNotNull("and one starts once it's gone", KeepWarmSession.fetches[app.dataStoreID])
        testScheduler.advanceUntilIdle()
    }

    /**
     * A view the pool drops while its copy opens, and the one that replaces it: the first open
     * comes to nothing, and the copy the second shows keeps its address and its guard.
     */
    @Test
    fun testAnOpenClosedMidwayLeavesTheNextCopyAlone() = runTest {
        val app = sessionApp
        saveCopy(recipeBox, shared, app.dataStoreID)
        val dropped = KeepWarmSession(app, { null }, this)
        val replacement = KeepWarmSession(app, { null }, this)
        // The store's lock keeps the first open reading the copy until its view is dropped.
        val opening = holdingTheLock(shared, app.dataStoreID) {
            val opening = async { dropped.open(app.name) }
            testScheduler.runCurrent()
            dropped.close()
            opening
        }
        assertNotNull(replacement.open(app.name))
        assertNull("the dropped view's open came to something", opening.await())
        KeepWarmSession.refreshIfDue(app, { null }, this, now = Instant.now() + 1.hours.toJavaDuration())
        assertNull("the replacement's copy lost its guard", KeepWarmSession.fetches[app.dataStoreID])
        assertEquals("the address goes to the replacement's copy", 200, replacement.server?.answer(CopyRequest("GET", "https://$appHost/"))?.status)
        replacement.close()
    }

    /**
     * A copy on screen as it turns 30 days old stays while its page does, and goes as the page
     * next appears: the page drops its view (AppPage.appeared), whose close then deletes the copy,
     * and the app's screen gets a new page, which finds none. Before its age, or with the clock
     * set back inside the day the store allows, an appearance changes nothing, and coming to the
     * front deletes no file a page shows.
     */
    @Test
    fun testACopyOnScreenPastItsAgeGoesWhenItsPageAppears() = runTest {
        val app = sessionApp
        val id = app.dataStoreID
        val now = Instant.now()
        val fetched = now - CopyStore.maxAge.toJavaDuration() + java.time.Duration.ofMinutes(1)
        saveCopy(recipeBox, shared, id, fetched = fetched)
        val session = KeepWarmSession(app, { null }, this)
        assertNotNull(session.open(app.name))
        for (at in listOf(now, fetched - java.time.Duration.ofHours(12))) assertFalse("past its age at $at", session.goesForAge(at))
        val aged = now + java.time.Duration.ofMinutes(2)
        // On screen through the deadline.
        shared.warm(aged)
        assertTrue("coming to the front took the files of a copy on screen", shared.exists(id))
        assertTrue(session.isOpen)

        assertTrue("past its age, the copy stays", session.goesForAge(aged))
        // As the pool drops its page (WebViewPool.replace).
        session.drop()
        testScheduler.advanceUntilIdle()
        assertFalse("the aged copy's view stayed open", session.isOpen)
        assertFalse(KeepWarmSession.isShowing(id))
        // It goes off the main thread.
        repeat(50) { if (shared.exists(id)) Thread.sleep(100) }
        assertFalse("the copy outlived its age", shared.exists(id))
        assertNull("a new page would show it", KeepWarmSession(app, { null }, this).open(app.name))
    }

    /** The same for a copy whose `maxAge` is an hour: its page shows it past the hour until it closes, and the close deletes it. */
    @Test
    fun testACopyOnScreenPastItsMaxAgeGoesWhenItsPageAppears() = runTest {
        val app = sessionApp
        val id = app.dataStoreID
        val now = Instant.now()
        saveCopy(recipeBox, shared, id, fetched = now - 1.hours.toJavaDuration() + java.time.Duration.ofMinutes(1), maxAge = JsonPrimitive(3600))
        val session = KeepWarmSession(app, { null }, this)
        assertNotNull(session.open(app.name))
        assertFalse("past its age before the hour", session.goesForAge(now))
        val aged = now + java.time.Duration.ofMinutes(2)
        shared.warm(aged)
        assertTrue("coming to the front took the files of a copy on screen", shared.exists(id))
        assertTrue(session.isOpen)
        assertTrue("past its age, the copy stays", session.goesForAge(aged))
        session.drop()
        testScheduler.advanceUntilIdle()
        assertFalse("the aged copy's view stayed open", session.isOpen)
        repeat(50) { if (shared.exists(id)) Thread.sleep(100) }
        assertFalse("the copy outlived its age", shared.exists(id))
    }

    /**
     * A fetch or the mailbox writing to the store as its aged copy's page appears: the view
     * closes, and the store stays until the write ends. The copy it lands is new, and stays.
     */
    @Test
    fun testAWriteUnderWayKeepsAnAgedCopysStore() = runTest {
        val app = sessionApp
        val id = app.dataStoreID
        val now = Instant.now()
        saveCopy(recipeBox, shared, id, fetched = now - CopyStore.maxAge.toJavaDuration() + java.time.Duration.ofMinutes(1))
        val session = KeepWarmSession(app, { null }, this)
        assertNotNull(session.open(app.name))
        val aged = now + java.time.Duration.ofMinutes(2)
        // Counted as CopyFetcher and the mailbox count theirs.
        shared.fetching(id, true)
        try {
            assertTrue("past its age, the copy stays", session.goesForAge(aged))
            session.drop()
            testScheduler.advanceUntilIdle()
            assertFalse("the aged copy's view stayed open", session.isOpen)
            // Long enough for the close's expiry, off the main thread.
            Thread.sleep(1_000)
            assertTrue("the store went under a write", shared.exists(id))
            shared.warm(aged)
            assertTrue("coming to the front took the store under a write", shared.exists(id))
            saveCopy(recipeBox, shared, id)
        } finally {
            shared.fetching(id, false)
        }
        shared.warm(aged)
        assertNotNull("the copy the write landed went", shared.stamp(id, aged))
    }

    /** A wake's revocation that comes while the copy opens waits for the open to end, and then has the store to itself. */
    @Test
    fun testARevocationWaitsOutAnOpenUnderWay() = runTest {
        val app = sessionApp
        saveCopy(recipeBox, shared, app.dataStoreID)
        val session = KeepWarmSession(app, { null }, this)
        // The store's lock keeps the open reading the copy until the revocation has come.
        val opening = holdingTheLock(shared, app.dataStoreID) {
            val opening = async { session.open(app.name) }
            testScheduler.runCurrent()
            // As Mailbox's revoke does: the page closes, then the wait.
            session.close()
            assertTrue("the open under way stopped counting as showing", KeepWarmSession.isShowing(app.dataStoreID))
            opening
        }
        KeepWarmSession.untilClosed(app.dataStoreID)
        assertEquals("the revocation's fetch", true, KeepWarmSession.fetch(app.dataStoreID, this) { true })
        assertNull(opening.await())
    }

    /**
     * The copy answers nothing until the page on screen has made way for it (AppPage.clearPage).
     * A page that doesn't keeps the copy closed, and a new copy may come again.
     */
    @Test
    fun testTheCopyAnswersOnlyOnceThePageMakesWay() = runTest {
        val app = sessionApp
        saveCopy(recipeBox, shared, app.dataStoreID)
        val session = KeepWarmSession(app, { null }, this)
        assertNull(session.open(app.name) { assertFalse("the copy answered before the page made way", session.isOpen); false })
        assertFalse(session.isOpen)
        KeepWarmSession.refreshIfDue(app, { null }, this, now = Instant.now() + 1.hours.toJavaDuration())
        assertNotNull("the copy that didn't open kept its guard", KeepWarmSession.fetches[app.dataStoreID])
        assertNotNull(session.open(app.name) { true })
        assertTrue(session.isOpen)
        session.close()
        testScheduler.advanceUntilIdle()
    }

    /**
     * The look as Ovenlight starts or comes to the front brings each due copy once the apps'
     * pages have had a moment to load, as a page waits, and leaves the app on screen to its
     * own page, whose fetch follows its load.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testTheLaunchFetchWaitsAndSkipsTheAppOnScreen() = runTest {
        val clients = FakeClients()
        val open = sessionApp
        val other = WebApp(name = "Notes", startURL = URI("https://notes.tailabc123.ts.net/"), discovered = true)
        val nodes = ownerServing(listOf(open, other), clients)
        nodes.openApp = { open }
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertEquals("both computers answered", mapOf(open.host to true, other.host to true), nodes.owner.answers.value)
        assertEquals("no fetch before the pages have settled", 0, clients.copySessions)
        nodes.pollingPaused = true
        advanceTimeBy(KeepWarm.settle.inWholeMilliseconds)
        assertEquals("only the app off screen", 1, clients.copySessions)
        KeepWarmSession.refreshIfDue(open, { null }, this)
        assertNotNull("the app on screen still fetches after its load", KeepWarmSession.fetches[open.dataStoreID])
    }

    /**
     * An app opened while the look's fetch waits: its page's own fetch, after its load, takes
     * the look's place, so the look's doesn't run while the page loads, and the page's isn't
     * dropped for it. The page's own keeps its place as the page loads again.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAPagesFetchReplacesOneStillWaiting() = runTest {
        val clients = FakeClients()
        val app = sessionApp
        val nodes = ownerServing(listOf(app), clients)
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertEquals("its computer answered", mapOf(app.host to true), nodes.owner.answers.value)
        nodes.pollingPaused = true
        val half = KeepWarm.settle.inWholeMilliseconds / 2
        advanceTimeBy(half)
        var pageSessions = 0
        KeepWarmSession.refreshIfDue(app, { pageSessions++; null }, this)
        val page = KeepWarmSession.fetches[app.dataStoreID]
        KeepWarmSession.refreshIfDue(app, { pageSessions++; null }, this)
        assertEquals("the page's fetch started its wait again", page, KeepWarmSession.fetches[app.dataStoreID])
        advanceTimeBy(half + 1)
        assertEquals("the look's fetch gave way", 0, clients.copySessions)
        advanceTimeBy(half)
        assertEquals("the page's own came once its page had settled", 1, pageSessions)
    }

    /**
     * An app opened while a look's fetch waits, from a screen still closing as the wait ends,
     * whose page loads only after it: the look's fetch leaves the app to its page and doesn't
     * count as a try, so the page's own fetch, which holds what this visit asked for, still runs.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testALooksFetchLeavesAnAppOpenedWhileItWaits() = runTest {
        val clients = FakeClients()
        val app = sessionApp
        val nodes = ownerServing(listOf(app), clients)
        val router = Router()
        router.present(RootSheet.Settings())
        router.sheetAppeared()
        nodes.openApp = { router.openOrOpening }
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertEquals("its computer answered", mapOf(app.host to true), nodes.owner.answers.value)
        nodes.pollingPaused = true
        // The look landed at once. Half a second before its wait ends, Settings opens the app,
        // whose page loads as the screen closes.
        advanceTimeBy(KeepWarm.settle.inWholeMilliseconds - 3_000)
        router.open(app)
        advanceTimeBy(1_000)
        assertEquals("the look's fetch asked while the app's page loads", 0, clients.copySessions)
        assertNull("the look's wait hasn't ended", KeepWarmSession.fetches[app.dataStoreID])
        router.sheetDismissed()
        assertEquals("the app opened", app, router.openApp.value)
        // The page finishes loading.
        var pageSessions = 0
        KeepWarmSession.refreshIfDue(app, { pageSessions++; null }, this)
        advanceTimeBy(KeepWarm.settle.inWholeMilliseconds + 1)
        assertEquals("the page's own fetch was dropped", 1, pageSessions)
    }

    /** Sam's phone, as [samsPhone] makes it. */
    private class SamsPhone(val nodes: NodeManager) {
        lateinit var app: WebApp
        lateinit var registry: AppRegistry
        lateinit var guests: GuestManager
        val router = Router()

        /** The copy in the app's page, if a test opens one, which closes as its page goes (AppPage.destroy). */
        @Volatile var page: KeepWarmSession? = null

        /** The name and ID its computer's whoami gives this phone's person, with no ID for null. */
        @Volatile var user = "Sam"
        @Volatile var person: String? = "guest:p-sam"

        /** Its computer's answers to copy fetches, by path, each ask for the manifest also sent to [asks]. */
        @Volatile var copy: Map<String, FetchResponse> = emptyMap()
        val asks = Channel<Unit>(Channel.UNLIMITED)

        /** Whether a copy fetch asks within a second, as each look's work goes on meanwhile. */
        suspend fun asked(): Boolean = withContext(Dispatchers.Default) { withTimeoutOrNull(1_000) { asks.receive() } } != null
    }

    /** Sam's phone, joined to an app shared with him, whose copy came a minute ago, unless not [withCopy]. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.samsPhone(withCopy: Boolean = true, renewPushKey: suspend (WebApp) -> Unit = {}): SamsPhone {
        val clients = FakeClients()
        val folder = Files.createTempDirectory("nodes").toFile().also(roots::add)
        val ovenlight = File(folder, "Ovenlight").apply { mkdirs() }
        val nodes = NodeManager(
            clients, MemoryStore(), MembershipStore(ovenlight), File(folder, "tailscale"),
            backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, {},
        )
        val phone = SamsPhone(nodes)
        val registry = offlineRegistry(ovenlight, discarding = { if (it == phone.app.id) phone.page?.drop() }).also { phone.registry = it }
        val guests = GuestManager(nodes, registry, phone.router, backgroundScope, { testScheduler.currentTime }, {}, renewPushKey = renewPushKey).also { phone.guests = it }
        clients.anyStatus = status("Running", peers = """"k1":{"HostName":"recipes","DNSName":"$appHost.","OS":"linux","Online":true,"UserID":1}""")
        clients.respond = { request ->
            when (val path = request.url.encodedPath) {
                "/__ovenlight/claim" -> FetchResponse(200, """{"name":"Sam"}""".toByteArray())
                "/__ovenlight/whoami" -> FetchResponse(200, """{"role":"guest","user":"${phone.user}"${phone.person?.let { ""","userId":"$it"""" }.orEmpty()}}""".toByteArray())
                "/__ovenlight/copy" -> phone.copy[path].also { phone.asks.trySend(Unit) }
                else -> phone.copy[path]
            }
        }
        guests.accept(
            InviteLink.parse(
                URI(
                    "ovenlight://join?app=recipes&control=https%3A%2F%2Fcontrolplane.tailscale.com&host=$appHost&invite=9d8c7b6a5f" +
                        "&key=" + "tskey-auth-" + "kGuest1-NotReal" + "&name=Recipe+Box&owner=Riley&to=Sam&v=1",
                ),
                allowLocalHTTP = false,
            ),
        )
        advanceTimeBy(5_000)
        phone.app = registry.apps.single()
        nodes.pollingPaused = true
        if (withCopy) saveCopy(recipeBox, shared, phone.app.dataStoreID, fetched = Instant.now().minusSeconds(60))
        nodes.appsForCopies = { registry.apps }
        nodes.openApp = { phone.router.openOrOpening }
        return phone
    }

    /**
     * A move: the look whose whoami gives this phone another person's ID brings the new person's
     * copy at once, though the copy here came a minute ago, and though hers was made before it,
     * as when another of her phones fetched first. A rename keeps the person's ID and the copy,
     * and the look after her copy came leaves it alone.
     */
    @Test
    fun testAMovedPhoneFetchesItsNewPersonsCopyAtOnce() = runTest {
        val phone = samsPhone()
        val id = phone.app.dataStoreID
        phone.user = "Sam Lee"
        phone.nodes.rediscover()
        assertFalse("a rename's look fetched a copy a minute old", phone.asked())
        assertNotNull("a rename's look took Sam's copy", shared.stamp(id))
        phone.copy = mapOf("/__ovenlight/copy" to FetchResponse(200, manifest(recipeBox, made = "2026-10-11T14:00:00Z", person = "guest:p-annie"))) +
            recipeBox.associate { "/__ovenlight/copy/" + sha(it.body) to FetchResponse(200, it.body.toByteArray()) }
        phone.person = "guest:p-annie"
        phone.nodes.rediscover()
        assertTrue("the look that found Annie fetched nothing", phone.asked())
        // It fetches off the test's thread.
        KeepWarmSession.fetches[id]?.join()
        assertEquals("Annie's copy, made before Sam's, was refused", "guest:p-annie", shared.stamp(id)?.person)
        phone.nodes.rediscover()
        assertFalse("the look after her copy came fetched again", phone.asked())
    }

    /**
     * The look that finds Annie drops Sam's copy as her ID comes, and its refresh, still seeing
     * Sam's stamp, asks for a drop too. Annie's copy is asked for once: on Android the second drop
     * can only cut a fetch's settle short, never one that has asked, so dropCopy needs no guard.
     */
    @Test
    fun testAMoveDropsTheOldPersonsCopyOnce() = runTest {
        val phone = samsPhone()
        val id = phone.app.dataStoreID
        phone.copy = mapOf("/__ovenlight/copy" to FetchResponse(200, manifest(recipeBox, made = "2026-10-11T14:00:00Z", person = "guest:p-annie"))) +
            recipeBox.associate { "/__ovenlight/copy/" + sha(it.body) to FetchResponse(200, it.body.toByteArray()) }
        phone.person = "guest:p-annie"
        phone.nodes.rediscover()
        assertTrue("the look that found Annie fetched nothing", phone.asked())
        KeepWarmSession.fetches[id]?.join()
        assertEquals("guest:p-annie", shared.stamp(id)?.person)
        assertFalse("a second drop asked again", phone.asked())
    }

    /**
     * A move while the app on the computer is down: the look whose whoami gives this phone another
     * person's ID deletes the copy built for the person before, though its fetch of the new
     * person's then gets the 503 such a computer answers. Annie's openings then find no copy of
     * Sam's to show, and none of Sam's comes in until a look takes the phone for Sam again.
     */
    @Test
    fun testAMovedPhoneDropsTheOldPersonsCopyWhenTheAppIsDown() = runTest {
        val phone = samsPhone()
        val id = phone.app.dataStoreID
        phone.copy = appDown
        phone.person = "guest:p-annie"
        phone.nodes.rediscover()
        assertTrue("the look asked for no copy of Annie's", phone.asked())
        KeepWarmSession.fetches[id]?.join()
        assertNull("the failed fetch left Sam's copy", shared.stamp(id))
        assertFalse(shared.exists(id))
        assertThrows("Sam's copy came back", IllegalArgumentException::class.java) { saveCopy(recipeBox, shared, id) }
        while (phone.asks.tryReceive().isSuccess) continue
        phone.person = "guest:p-sam"
        phone.nodes.rediscover()
        // The move back's drop, whose removal would otherwise take the bodies from under the copy saved here.
        assertTrue("moved back, the look asked for no copy of Sam's", phone.asked())
        KeepWarmSession.fetches[id]?.join()
        saveCopy(recipeBox, shared, id)
        assertEquals("moved back, Sam's copy stayed out", "guest:p-sam", shared.stamp(id)?.person)
    }

    /** What the computer answers a copy fetch while the app on it is down. */
    private val appDown = mapOf(
        "/__ovenlight/copy" to FetchResponse(503, """{"error":"The app didn't answer.","code":"unavailable"}""".toByteArray(), mapOf("Ovenlight-Error" to "unavailable")),
    )

    /**
     * A move while the app on the computer is down, after Annie opened it, so Sam's copy showed,
     * and switched away: the look that finds Annie closes the page the pool kept, as access ending
     * closes an app's, drops Sam's copy and asks for hers.
     */
    @Test
    fun testAMovedPhoneDropsTheOldPersonsCopyAPageShows() = runTest {
        val phone = samsPhone()
        val id = phone.app.dataStoreID
        val page = KeepWarmSession(phone.app, { null }, this).also { phone.page = it }
        assertNotNull(page.open(phone.app.name))
        phone.copy = appDown
        phone.person = "guest:p-annie"
        phone.nodes.rediscover()
        assertTrue("the look asked for no copy of Annie's", phone.asked())
        assertFalse("the pool kept the page", page.isOpen)
        assertFalse("the page kept Sam's copy", shared.exists(id))
    }

    /**
     * The same with the app on screen as Annie comes back to Ovenlight: the look closes it, as
     * access ending does, rather than leave Sam's copy in front of her.
     */
    @Test
    fun testAMovedPhoneClosesTheOldPersonsCopyOnScreen() = runTest {
        val phone = samsPhone()
        val id = phone.app.dataStoreID
        val page = KeepWarmSession(phone.app, { null }, this).also { phone.page = it }
        assertNotNull(page.open(phone.app.name))
        phone.router.open(phone.app)
        phone.copy = appDown
        phone.person = "guest:p-annie"
        phone.nodes.rediscover()
        assertTrue("the look asked for no copy of Annie's", phone.asked())
        assertNull("Sam's copy stayed on screen", phone.router.openApp.value)
        assertFalse("the pool kept the page", page.isOpen)
        assertFalse("the page kept Sam's copy", shared.exists(id))
    }

    /**
     * A move that closes Sam's copy on screen says so once the page has closed, with the name the
     * moving whoami gives, though the look renames the phone only after its answers. The whoamis
     * that repeat the move say nothing more.
     */
    @Test
    fun testAMoveClosingTheCopyOnScreenSaysSoOnce() = runTest {
        val phone = samsPhone()
        val page = KeepWarmSession(phone.app, { null }, this).also { phone.page = it }
        assertNotNull(page.open(phone.app.name))
        phone.router.open(phone.app)
        phone.router.appAppeared()
        phone.copy = appDown
        phone.user = "Annie"
        phone.person = "guest:p-annie"
        phone.nodes.rediscover()
        assertTrue("the look asked for no copy of Annie's", phone.asked())
        assertNull("Sam's copy stayed on screen", phone.router.openApp.value)
        assertNull("the notice came before the page closed", phone.guests.notice.value)
        phone.router.appDismissed()
        assertEquals("Now shared as Annie", phone.guests.notice.value?.title)
        assertEquals("Riley moved this phone to Annie, so Ovenlight closed Recipe Box. Open it again to use it as Annie.", phone.guests.notice.value?.message)
        phone.guests.notice.value = null
        phone.nodes.rediscover()
        phone.nodes.node(phone.app)!!.canReach(phone.app)
        testScheduler.runCurrent()
        assertNull("a whoami repeating the move said so again", phone.guests.notice.value)
    }

    /** A move with no page of the copy on screen says nothing, though it closes the page the pool kept. */
    @Test
    fun testAMoveWithNothingOnScreenSaysNothing() = runTest {
        val phone = samsPhone()
        val page = KeepWarmSession(phone.app, { null }, this).also { phone.page = it }
        assertNotNull(page.open(phone.app.name))
        phone.copy = appDown
        phone.user = "Annie"
        phone.person = "guest:p-annie"
        phone.nodes.rediscover()
        assertTrue("the look asked for no copy of Annie's", phone.asked())
        assertFalse("the pool kept the page", page.isOpen)
        testScheduler.runCurrent()
        assertNull("a move with nothing on screen said so", phone.guests.notice.value)
    }

    /**
     * A starter's copy, as an invite's mailbox copy comes, on screen in a page: its claim may
     * settle to the person this phone already is, so the first whoami, from the page gate as the
     * app goes live, may name someone other than the starter's person. It sets the record without
     * the drop that closes the page: nothing has been taken for anyone before.
     */
    @Test
    fun testAStarterLeavesThePersonToTheFirstWhoami() = runTest {
        val phone = samsPhone(withCopy = false)
        val id = phone.app.dataStoreID
        // A real starter comes before any claim, so no whoami has named a person yet: past the join's own look, none has.
        testScheduler.runCurrent()
        shared.removePerson(id)
        for (answer in recipeBox) shared.writeBody(answer.body.toByteArray(), sha(answer.body), id)
        shared.commit(manifest(recipeBox), Instant.now().minusSeconds(60), id, names = false)
        assertNull("the starter named a person", shared.person(id))
        val page = KeepWarmSession(phone.app, { null }, this).also { phone.page = it }
        assertNotNull("the starter opens as any copy does", page.open(phone.app.name))
        phone.router.open(phone.app)
        phone.copy = appDown
        phone.person = "guest:p-annie"
        assertEquals(Reach.Reached, phone.nodes.node(phone.app)!!.canReach(phone.app))
        assertEquals("the first whoami's person", "guest:p-annie", shared.person(id))
        assertFalse("the whoami dropped the copy", phone.asked())
        assertNotNull("the whoami closed the starter's page", phone.router.openApp.value)
        assertTrue("the whoami closed the pool's page", page.isOpen)
        assertTrue("the whoami took the copy", shared.exists(id))
    }

    /**
     * The same when the page gate's whoami finds the move, as the retry under the copy asks: it
     * takes the phone for Annie and closes Sam's copy, with no look.
     */
    @Test
    fun testTheGatesWhoamiClosesTheOldPersonsCopyOnScreen() = runTest {
        val phone = samsPhone()
        val id = phone.app.dataStoreID
        val page = KeepWarmSession(phone.app, { null }, this).also { phone.page = it }
        assertNotNull(page.open(phone.app.name))
        phone.router.open(phone.app)
        phone.copy = appDown
        phone.user = "Annie"
        phone.person = "guest:p-annie"
        assertEquals(Reach.Reached, phone.nodes.node(phone.app)!!.canReach(phone.app))
        assertEquals("the gate's whoami kept the phone Sam's", "guest:p-annie", CopyStore.shared.person(id))
        assertTrue("the gate asked for no copy of Annie's", phone.asked())
        assertNull("Sam's copy stayed on screen", phone.router.openApp.value)
        assertEquals("the gate renamed the phone", "Sam", phone.nodes.memberships[phone.app.membershipID!!]?.guestName)
        assertEquals("the notice didn't name the gate's whoami's person", "Now shared as Annie", phone.guests.notice.value?.title)
        assertFalse("the pool kept the page", page.isOpen)
        assertFalse("the page kept Sam's copy", shared.exists(id))
    }

    /**
     * A page still opening Sam's copy as the move's drop runs, which the pages closing didn't
     * reach, holds the drop off until its open ends: the next look, finding Sam's copy for Annie,
     * drops it then and asks for hers.
     */
    @Test
    fun testAPageStillOpeningPutsTheDropOffToTheNextLook() = runTest {
        val phone = samsPhone()
        val id = phone.app.dataStoreID
        val page = KeepWarmSession(phone.app, { null }, this)
        assertNotNull(page.open(phone.app.name))
        phone.copy = appDown
        phone.person = "guest:p-annie"
        phone.nodes.rediscover()
        assertFalse("the drop asked under the page", phone.asked())
        assertTrue("the drop took Sam's copy from under the page", shared.exists(id))
        page.close()
        phone.nodes.rediscover()
        assertTrue("the next look asked for no copy of Annie's", phone.asked())
        assertFalse("the next look left Sam's copy", shared.exists(id))
    }

    /**
     * A look that takes this phone for someone other than the person its copy was built for, as
     * after a move, before anything drops the copy, as when a launch's look answers before the
     * copy's stamp is read: opening the app shows no copy of the person's before. One built for
     * the person the look gave opens.
     */
    @Test
    fun testACopyBuiltForAnotherPersonDoesntOpen() = runTest {
        val phone = samsPhone()
        val node = phone.nodes.node(phone.app)
        CopyStore.shared.see("guest:p-annie", phone.app.dataStoreID)
        assertNull("Sam's copy opened for Annie", KeepWarmSession.create(phone.app, node, this)?.open(phone.app.name))
        CopyStore.shared.see("guest:p-sam", phone.app.dataStoreID)
        val session = KeepWarmSession.create(phone.app, node, this)
        assertNotNull("Sam's copy didn't open for him", session?.open(phone.app.name))
        session?.close()
    }

    /**
     * A starter copy past the expiry its connector signed into it doesn't open, though the sweep
     * that removes it (GuestManager.resumePending) hasn't run, as with Ovenlight in front all
     * along. One before its expiry opens.
     */
    @Test
    fun testAStarterPastItsExpiryDoesntOpen() = runTest {
        val app = sessionApp.copy(starterExpires = Instant.now().minusSeconds(1))
        saveCopy(recipeBox, shared, app.dataStoreID)
        assertNull("a starter past its expiry opened", KeepWarmSession(app, { null }, this).open(app.name))
        val session = KeepWarmSession(app.copy(starterExpires = Instant.now().plusSeconds(3600)), { null }, this)
        assertNotNull("a starter before its expiry didn't open", session.open(app.name))
        session.close()
    }

    /**
     * A look's own whoami answers, through the node: one with Annie's ID takes the phone for her.
     * A look whose answers name no one, as one cut short or from a 1.0.x connector, changes
     * nothing, though it ends after hers.
     */
    @Test
    fun testALooksWhoamiDecidesWhoseCopyStays() = runTest {
        val phone = samsPhone()
        val id = phone.app.dataStoreID
        phone.person = "guest:p-annie"
        phone.nodes.rediscover()
        // The ask follows the drop's removal of Sam's copy, so the test doesn't end under it.
        assertTrue("the look asked for no copy of Annie's", phone.asked())
        assertEquals("guest:p-annie", CopyStore.shared.person(id))
        phone.person = null
        phone.nodes.rediscover()
        assertEquals("a look that named no one changed the person", "guest:p-annie", CopyStore.shared.person(id))
    }

    /**
     * Android only: a launch's look that answers before the copies' stamps are read drops Sam's
     * copy all the same, as a copy not read yet counts as someone else's, and asks for Annie's.
     */
    @Test
    fun testALookBeforeTheStampsAreReadStillDropsTheOldPersonsCopy() = runTest {
        val phone = samsPhone()
        val id = phone.app.dataStoreID
        // A launch: the copy is on disk, its stamp not read yet.
        CopyStore.shared = CopyStore(shared.root, sharedSeal)
        phone.copy = appDown
        phone.person = "guest:p-annie"
        phone.nodes.rediscover()
        assertTrue("the look asked for no copy of Annie's", phone.asked())
        assertFalse("Sam's copy stayed", CopyStore.shared.exists(id))
    }

    /**
     * A move the mailbox finds first, as while Ovenlight is away: it refuses Annie's copy and
     * takes Sam's with it. The look that then takes the phone for her, with no copy here to tell
     * of the move, asks for her copy at once, and the fetch brings it.
     */
    @Test
    fun testALookAfterTheMailboxWipedTheCopyBringsTheNewPersons() = runTest {
        val phone = samsPhone()
        val id = phone.app.dataStoreID
        val box = Box(phone.app)
        box.serveCopy("2026-10-23T19:00:00Z", 1761244200001, "guest:p-annie")
        // A minute after Annie's copy was made, so it isn't refused for its age.
        assertEquals(Mailbox.Outcome.Refused, box.mailbox.refresh(box.target, unlocked = true, now = Instant.parse("2026-10-23T19:01:00Z")))
        assertFalse(CopyStore.shared.exists(id))
        phone.copy = mapOf("/__ovenlight/copy" to FetchResponse(200, manifest(recipeBox, person = "guest:p-annie"))) +
            recipeBox.associate { "/__ovenlight/copy/" + sha(it.body) to FetchResponse(200, it.body.toByteArray()) }
        phone.person = "guest:p-annie"
        phone.nodes.rediscover()
        assertEquals("guest:p-annie", CopyStore.shared.person(id))
        assertTrue("the look asked for no copy of Annie's", phone.asked())
        // It fetches off the test's thread.
        KeepWarmSession.fetches[id]?.join()
        assertEquals("guest:p-annie", CopyStore.shared.copy(id)?.manifest?.person)
    }

    /**
     * A move by mistake and back, both whoamis heard before the drop the first started has run:
     * the drop finds Sam's copy, his again, and keeps it, and still makes his fetch due.
     */
    @Test
    fun testADropThatFindsItsOwnPersonsCopyKeepsIt() = runTest {
        val phone = samsPhone(withCopy = false)
        val id = phone.app.dataStoreID
        val node = phone.nodes.node(phone.app)!!
        val host = Discovery.normalizedHost(phone.app.host)
        // Fetched an hour ago by the clock the drop reads: young, and not so recent that no fetch is due.
        saveCopy(recipeBox, shared, id, fetched = Instant.now() - 1.hours.toJavaDuration())
        node.onPersonID(host, "guest:p-annie", null)
        node.onPersonID(host, "guest:p-sam", null)
        // The drops run once the test waits, up to the fetch they make due, which finds nothing on the computer.
        val asked = phone.asked()
        KeepWarmSession.fetches[id]?.join()
        assertEquals("the drop took Sam's own copy", "guest:p-sam", shared.stamp(id)?.person)
        assertTrue("the drop made no fetch due", asked)
    }

    /**
     * Any order of what this phone hears of whom it is (the whoamis of looks and openings, copies
     * from the computer and its 404s, mailbox copies and `off`s, relaunches) through moves and
     * moves back keeps the person's promises after every step, through the app's own node and
     * store: only the person the computer last named, or with none yet the first copy's, has a
     * copy here that opens ([CopyStore.person]), which a relaunch or a removal keeps; a mailbox
     * copy for them comes in, and one for anyone else not yet taken leaves no copy here; and once
     * the drop a change starts has run, no one else's copy is here and a fetch has asked for
     * theirs. A whoami drops nothing until the main thread is free, as at the next step that
     * waits on anything, so another person's copy is here meanwhile.
     */
    @Test
    fun testAnyOrderOfWhatThePhoneHearsKeepsItsPerson() = runTest {
        val people = listOf("guest:p-sam", "guest:p-annie")
        for (seed in 1L..3L) {
            setUp()
            val phone = samsPhone(withCopy = false)
            val app = phone.app
            val id = app.dataStoreID
            val node = phone.nodes.node(app)!!
            val box = Box(app)
            val random = Random(seed)
            var who = people[0]
            // Whom the join's own whoamis took the phone for, if they asked.
            var expected = CopyStore.shared.person(id)
            var dropping = false
            var clock = AdminAPI.parseDate("2026-10-23T18:30:00Z")!!
            // The relay's object for this phone: Sam's copy, until a round.
            var slotPerson: String? = people[0]
            var slotSeq = 1761244200000
            box.serveCopy(clock.toString(), slotSeq, people[0])
            var taken = 0L
            for (step in 0 until 150) {
                clock = clock.plusSeconds(60)
                val context = "seed $seed, step $step"
                val move = random.nextInt(9)
                // A drop runs once the main thread is free, before the work of any step that waits.
                if (move >= 2) {
                    if (dropping) {
                        assertTrue("$context: the person changed, and no fetch asked for theirs", phone.asked())
                        dropping = false
                    }
                    // No fetch under way, so the next ask is a drop's.
                    while (true) (KeepWarmSession.fetches[id] ?: break).run { cancel(); join() }
                    while (phone.asks.tryReceive().isSuccess) continue
                }
                when (move) {
                    0 -> who = people[1 - people.indexOf(who)]
                    1 -> {
                        // The connector's round: the off record or the person's copy, under a higher seq,
                        // each for the person it takes the phone for.
                        slotPerson = if (random.nextBoolean()) null else who
                        slotSeq++
                        val person = slotPerson
                        if (person != null) box.serveCopy(clock.toString(), slotSeq, person) else box.serveOff(clock.toString(), slotSeq, who)
                    }
                    2, 3 -> {
                        phone.person = who
                        dropping = expected?.let { it != who } ?: false
                        if (move == 2) phone.nodes.rediscover() else node.canReach(app)
                        expected = who
                    }
                    // Nothing but the drop.
                    4 -> Unit
                    5 -> {
                        val outcome = box.direct(clock.toString(), clock, who)
                        assertEquals(context, if (expected == null || expected == who) CopyFetcher.Outcome.Updated else CopyFetcher.Outcome.Failed, outcome)
                        if (expected == null) expected = who
                    }
                    6 -> {
                        box.answers["/__ovenlight/copy"] = FetchResponse(404, """{"code":"not_found"}""".toByteArray())
                        CopyFetcher.refresh(app.host, "/", id, box.send, CopyStore.shared, clock)
                        assertFalse(context, CopyStore.shared.exists(id))
                    }
                    7 -> {
                        val record = expected
                        val outcome = box.mailbox.refresh(box.target, unlocked = true, clock)
                        if (outcome in setOf(Mailbox.Outcome.Updated, Mailbox.Outcome.Off, Mailbox.Outcome.Unchanged)) taken = slotSeq
                        if (outcome == Mailbox.Outcome.Updated && record == null) expected = slotPerson
                        if (slotPerson != null && (record == null || slotPerson == record)) {
                            assertTrue("$context: a copy for the phone's person didn't come in", outcome in setOf(Mailbox.Outcome.Updated, Mailbox.Outcome.Unchanged))
                        } else if (slotPerson != null && slotSeq > taken) {
                            assertEquals(context, Mailbox.Outcome.Refused, outcome)
                            assertFalse("$context: a copy stayed though the mailbox brought another person's", CopyStore.shared.exists(id))
                        }
                    }
                    else -> {
                        // Ovenlight starting again, and coming to the front.
                        CopyStore.shared = CopyStore(shared.root, sharedSeal).also { it.warm(clock) }
                        box.mailbox = box.open()
                    }
                }
                assertEquals("$context: the phone's person", expected, CopyStore.shared.person(id))
                CopyStore.shared.copy(id, clock)?.let { assertEquals("$context: a copy opens for someone else", expected, it.manifest.person) }
                if (!dropping) CopyStore.shared.stamp(id, clock)?.let { assertEquals("$context: a copy here for someone else, its drop run", expected, it.person) }
            }
        }
    }

    /** Pilot Light's mailbox for [app], over the app's own store ([CopyStore.shared]), and the answers to it and to copy fetches, by path. */
    private inner class Box(private val app: WebApp) {
        private val sealing = FakeSealing()
        private val key = sealing.newPushKey()
        private val dir = Files.createTempDirectory("box").toFile().also(roots::add)
        val target = Mailbox.Target(app.host, app.dataStoreID, "/", key, sealing.slotName(sealing.publicKey(key)))
        val answers = mutableMapOf("/v1/box/c/${MailboxVectors.CHUNK}" to FetchResponse(200, MailboxVectors.bodySealed))
        val send: Send = { answers[it.url.encodedPath] }
        var mailbox = open()

        /** As Ovenlight starts again: the mailbox reads what's on disk, over the store as it is now. */
        fun open() = Mailbox("https://relay.test/", send, CopyStore.shared, MailboxLedger(File(dir, "mailbox.json")), File(dir, "staged"), sealing)

        /** Serves the vectors' copy as the app's computer would make it at [made], under [seq], built for [person]. */
        fun serveCopy(made: String, seq: Long, person: String) = serve(remade("copy", made, seq, person, app.host), seq)

        /** Serves an `off` record for [person], made at [made], under [seq]. */
        fun serveOff(made: String, seq: Long, person: String) = serve(remade("off", made, seq, person, app.host), seq)

        private fun serve(plain: ByteArray, seq: Long) {
            answers["/v1/box/m/${target.slot}"] = FetchResponse(200, sealing.seal(plain, key), mapOf("ETag" to "\"$seq\""))
        }

        /** A copy brought from the computer (CopyFetcher), made at [made], which came at [at], built for [person]. */
        suspend fun direct(made: String, at: Instant, person: String): CopyFetcher.Outcome {
            val body = MailboxVectors.bodyPlain
            answers["/__ovenlight/copy"] = FetchResponse(200, manifest(listOf(Answer("/", body = body)), made = made, person = person))
            answers["/__ovenlight/copy/${MailboxVectors.bodySHA256}"] = FetchResponse(200, body.toByteArray())
            return CopyFetcher.refresh(app.host, "/", app.dataStoreID, send, CopyStore.shared, at)
        }
    }

    /**
     * A look's fetch that asked and found no copy, as a guest's does before their first opening
     * since Keep Warm covered guests, doesn't stand for the page's: the app opened just after
     * still fetches once its page has settled, since its load is what makes the copy. A look's
     * own next try still waits.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testALooksTryLeavesAPageItsOwn() = runTest {
        val app = sessionApp
        val noCopy: Send = { FetchResponse(404) }
        KeepWarmSession.refreshIfDue(app, { noCopy }, this, afterLook = true)
        advanceTimeBy(KeepWarm.settle.inWholeMilliseconds + 1)
        // It asks off the test's thread.
        KeepWarmSession.fetches[app.dataStoreID]?.join()
        var looks = 0
        KeepWarmSession.refreshIfDue(app, { looks++; null }, this, afterLook = true)
        assertNull("a look's fetch started right after the last", KeepWarmSession.fetches[app.dataStoreID])
        var pageSessions = 0
        KeepWarmSession.refreshIfDue(app, { pageSessions++; null }, this)
        advanceTimeBy(KeepWarm.settle.inWholeMilliseconds + 1)
        assertEquals("the page's own fetch was dropped for the look's try", 1, pageSessions)
        assertEquals(0, looks)
    }

    /**
     * Ovenlight leaving ends every fetch still in its wait, and starts none until it's back: a
     * wait counts only time in front, and one that hasn't asked never counted as a try, so the
     * return's look and the page back on screen each start their own. A fetch that has asked runs
     * on.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAWaitCountsOnlyTimeInFront() = runTest {
        val asking = sessionApp
        val look = WebApp(name = "Notes", startURL = URI("https://notes.tailabc123.ts.net/"), discovered = true)
        val page = WebApp(name = "Garden", startURL = URI("https://garden.tailabc123.ts.net/"), discovered = true)
        // Its computer is making the copy.
        val making: Send = { awaitCancellation() }
        KeepWarmSession.refreshIfDue(asking, { making }, this)
        advanceTimeBy(KeepWarm.settle.inWholeMilliseconds + 1)
        val under = KeepWarmSession.fetches[asking.dataStoreID]
        assertNotNull("the fetch that asked isn't under way", under)
        val asked = mutableListOf<String>()
        KeepWarmSession.refreshIfDue(look, { asked += look.name; null }, this, afterLook = true)
        KeepWarmSession.refreshIfDue(page, { asked += page.name; null }, this)
        KeepWarmSession.setAway(true)
        try {
            assertNull("a look's fetch still waits", KeepWarmSession.fetches[look.dataStoreID])
            assertNull("a page's fetch still waits", KeepWarmSession.fetches[page.dataStoreID])
            assertSame("the fetch that asked was dropped", under, KeepWarmSession.fetches[asking.dataStoreID])
            assertTrue("the fetch that asked was cancelled", under!!.isActive)
            // A look that lands, and a page that loads, once Ovenlight has left.
            KeepWarmSession.refreshIfDue(look, { asked += look.name; null }, this, afterLook = true)
            KeepWarmSession.refreshIfDue(page, { asked += page.name; null }, this)
            assertNull("a look's fetch started while Ovenlight was away", KeepWarmSession.fetches[look.dataStoreID])
            assertNull("a page's fetch started while Ovenlight was away", KeepWarmSession.fetches[page.dataStoreID])
            advanceTimeBy(KeepWarm.settle.inWholeMilliseconds + 1)
            assertEquals("a fetch asked after Ovenlight left", emptyList<String>(), asked)
        } finally {
            // Back in front.
            KeepWarmSession.setAway(false)
        }
        KeepWarmSession.refreshIfDue(page, { asked += page.name; null }, this)
        assertNotNull("the fetch that ended counted as a try", KeepWarmSession.fetches[page.dataStoreID])
        KeepWarmSession.removing(asking.dataStoreID) {}
    }

    /**
     * The node's own screen over a loaded live page ends the page's typing (AppPageView takes its
     * keys while the screen is up): its keyboard goes, and keys reach nothing under the screen.
     */
    @Test
    fun testTakeKeysEndsTheTypingInAView() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        // A field stands in for the page: Robolectric's WebView never takes focus.
        val page = EditText(activity).also(activity::setContentView)
        shadowOf(Looper.getMainLooper()).idle()
        val keyboard = activity.getSystemService(InputMethodManager::class.java)
        assertTrue("the page didn't take focus", page.requestFocus())
        keyboard.showSoftInput(page, 0)
        page.takeKeys(false)
        assertFalse("the page under the node's screen kept its focus", page.hasFocus())
        assertFalse("its keyboard stayed up", shadowOf(keyboard).isSoftInputVisible)
        assertFalse("keys could reach it under the screen", page.requestFocus())
        page.takeKeys(true)
        assertTrue("the page takes keys again once the screen goes", page.requestFocus())
    }

    /**
     * Android only: every cover over the page ends its typing, not only the node's screen, as
     * TalkBack and touches already stop at each one. Once the cover goes, the page has its focus back.
     */
    @Test
    fun testEveryCoverEndsThePagesTyping() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        // A field stands in for the page: Robolectric's WebView never takes focus.
        val page = EditText(activity).also(activity::setContentView)
        shadowOf(Looper.getMainLooper()).idle()
        val keyboard = activity.getSystemService(InputMethodManager::class.java)
        val covers = listOf(
            Cover.Placeholder, Cover.CantReach("x"), Cover.CouldNotConnect, Cover.Offline, Cover.Error("x"), Cover.Node(NodeActionOverlay.Action.SignIn),
        )
        for (cover in covers) {
            assertTrue("the page didn't take focus before $cover", page.requestFocus())
            keyboard.showSoftInput(page, 0)
            page.coveredBy(cover)
            assertFalse("the page under $cover kept its focus", page.hasFocus())
            assertFalse("its keyboard stayed up under $cover", shadowOf(keyboard).isSoftInputVisible)
            assertFalse("keys could reach it under $cover", page.requestFocus())
            page.coveredBy(Cover.None)
            assertTrue("the page didn't have its focus back once $cover went", page.hasFocus())
        }
    }

    /** Under TalkBack, the page takes TalkBack's focus once as each cover leaves, since it was on the cover. */
    @Test
    fun testCoverLeavingFocusesPage() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val page = EditText(activity).also(activity::setContentView)
        shadowOf(Looper.getMainLooper()).idle()
        val manager = shadowOf(activity.getSystemService(AccessibilityManager::class.java))
        manager.setEnabled(true)
        manager.setTouchExplorationEnabled(true)
        fun focused() = page.createAccessibilityNodeInfo().isAccessibilityFocused
        page.coveredBy(Cover.None)
        assertFalse("focused with no cover leaving", focused())
        page.coveredBy(Cover.Placeholder)
        page.coveredBy(Cover.None)
        assertTrue("the page didn't take TalkBack's focus as the cover went", focused())
        page.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS, null)
        page.coveredBy(Cover.None)
        assertFalse("focused again with no cover leaving", focused())
        manager.setTouchExplorationEnabled(false)
        page.coveredBy(Cover.Placeholder)
        page.coveredBy(Cover.None)
        assertFalse("focused without TalkBack", focused())
    }

    /**
     * A copy fetched, or a try asked, while the phone's clock ran ahead, and the clock set right
     * since: a new copy is due, as a time ahead of now counts as long ago, rather than waiting for
     * the clock to catch up. A try that got no session asked nothing, so it doesn't count. The
     * mailbox is asked by the same rule.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testACopyFetchedAheadOfTheClockIsDue() = runTest {
        val fetched = sessionApp
        val asked = WebApp(name = "Notes", startURL = URI("https://notes.tailabc123.ts.net/"), discovered = true)
        saveCopy(recipeBox, shared, fetched.dataStoreID, fetched = Instant.now() + 24.hours.toJavaDuration())
        KeepWarmSession.refreshIfDue(fetched, { null }, this)
        assertNotNull("a copy fetched a day ahead counts as recent", KeepWarmSession.fetches[fetched.dataStoreID])
        var sessions = 0
        KeepWarmSession.refreshIfDue(asked, { sessions++; null }, this)
        advanceTimeBy(KeepWarm.settle.inWholeMilliseconds + 1)
        assertEquals(1, sessions)
        // A try that asks, and the clock set a day back.
        val noCopy: Send = { FetchResponse(404) }
        KeepWarmSession.refreshIfDue(asked, { noCopy }, this)
        assertNotNull("a try that got no session counted", KeepWarmSession.fetches[asked.dataStoreID])
        advanceTimeBy(KeepWarm.settle.inWholeMilliseconds + 1)
        // It asks off the test's thread.
        KeepWarmSession.fetches[asked.dataStoreID]?.join()
        KeepWarmSession.refreshIfDue(asked, { null }, this)
        assertNull("the try didn't count", KeepWarmSession.fetches[asked.dataStoreID])
        KeepWarmSession.refreshIfDue(asked, { null }, this, now = Instant.now() - 24.hours.toJavaDuration())
        assertNotNull("a try a day ahead counts as recent", KeepWarmSession.fetches[asked.dataStoreID])
        testScheduler.advanceUntilIdle()

        // A relay that never leaves the test, with no copy for either.
        val relayAsks = Channel<Unit>(Channel.UNLIMITED)
        val folder = Files.createTempDirectory("mailbox").toFile().also(roots::add)
        val sealing = FakeSealing()
        val keys = PushKeys(File(folder, "push-keys.json"), KeySeal.random(), sealing)
        for (app in listOf(fetched, asked)) keys.key(app.host, owner = true, create = true)
        val mailbox = Mailbox("https://relay.example/", { relayAsks.send(Unit); FetchResponse(404) }, shared, MailboxLedger(File(folder, "mailbox.json")), File(folder, "staged"), sealing)
        val refresh = MailboxRefresh(mailbox, keys, sealing, shared, apps = { listOf(fetched, asked) }, accessEnded = {}, backgroundScope, hasPilotLight = { true })
        // The fetch starts in the background scope, which runCurrent runs and advanceUntilIdle
        // leaves, and asks off the test's thread: the test waits for its job, not the clock.
        suspend fun asks(app: WebApp, now: Instant): Boolean {
            refresh.fetchIfDue(app, now)
            testScheduler.runCurrent()
            KeepWarmSession.fetches[app.dataStoreID]?.join()
            testScheduler.runCurrent()
            return relayAsks.tryReceive().isSuccess
        }
        val now = Instant.now()
        assertTrue("the mailbox, for a copy fetched a day ahead", asks(fetched, now))
        assertTrue(asks(asked, now + 24.hours.toJavaDuration()))
        assertTrue("the mailbox, asked a day ahead", asks(asked, now))
    }

    // A key made anew wipes the host's copies

    /** The relay, as each path answers, each ask waiting first for [hold]. */
    private class Relay {
        val answers = java.util.concurrent.ConcurrentHashMap<String, FetchResponse>()
        @Volatile var hold: (suspend (path: String) -> Unit)? = null
        val send: Send = { request -> request.url.encodedPath.let { path -> hold?.invoke(path); answers[path] } }
    }

    /** Sam's phone ([samsPhone]) with Pilot Light: the app's push key, the relay's mailbox and its fetches, wired as the app model wires them. */
    private class Claiming(val phone: SamsPhone, val folder: File, val keys: PushKeys, val sealing: FakeSealing, val relay: Relay, val mailbox: Mailbox) {
        lateinit var refresh: MailboxRefresh
        lateinit var push: PushRegistration
        val app: WebApp get() = phone.app

        /** Runs as each fetch's key is read, off the test's thread. */
        @Volatile var reading: (() -> Unit)? = null

        /** Runs as the mailbox closes a page's copy. */
        @Volatile var closing: ((WebApp) -> Unit)? = null

        /** The relay's copy of the app, sealed to [key], under [seq], for Sam. */
        fun serve(key: ByteArray, seq: Long = 1) {
            relay.answers["/v1/box/m/${sealing.slotName(sealing.publicKey(key))}"] =
                FetchResponse(200, sealing.seal(remade("copy", made(seq), seq, person = "guest:p-sam", host = appHost), key), mapOf("ETag" to "\"$seq\""))
            relay.answers["/v1/box/c/${MailboxVectors.CHUNK}"] = FetchResponse(200, MailboxVectors.bodySealed)
        }

        /** An hour ago, a second later for each [seq]. */
        fun made(seq: Long): String = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.HOURS).minusSeconds(3600 - seq).toString()
    }

    /** [Claiming] over the keys sealed by [seal], whose fetches see [apps] of the registry's, and whose key made anew asks for a new copy unless not [refetch]. */
    private suspend fun TestScope.claiming(seal: CopySeal = KeySeal.random(), apps: (List<WebApp>) -> List<WebApp> = { it }, refetch: Boolean = true): Claiming {
        lateinit var c: Claiming
        val phone = samsPhone(withCopy = false) { app -> c.push.renew(app) { c.refresh.wipe(app, it) } }
        val folder = Files.createTempDirectory("claiming").toFile().also(roots::add)
        val sealing = FakeSealing()
        val keys = PushKeys(File(folder, "push-keys.json"), seal, sealing)
        val relay = Relay()
        c = Claiming(phone, folder, keys, sealing, relay, Mailbox("https://relay.test/", relay.send, shared, MailboxLedger(File(folder, "mailbox.json")), File(folder, "staged"), sealing))
        val reading = object : Sealing by sealing {
            override fun slotName(publicKey: ByteArray): String = sealing.slotName(publicKey).also { c.reading?.invoke() }
        }
        c.refresh = MailboxRefresh(
            c.mailbox, keys, reading, shared, apps = { apps(phone.registry.apps) }, accessEnded = { phone.guests.accessEnded(it) }, backgroundScope, hasPilotLight = { true },
            closePages = { app -> c.closing?.invoke(app); phone.guests.closePages(listOf(app)) }, copySession = { if (refetch) phone.nodes.copySession(it) else null },
        )
        keys.lost = c.refresh::lost
        c.push = PushRegistration(keys, MemoryStore(), phone.nodes, backgroundScope, FakeNotices(), FakeAddress(), { phone.registry.apps }, io = StandardTestDispatcher(testScheduler))
        return c
    }

    /** A fresh invite's claim of the app already here, as its owner's after removing Sam, once its join ends. */
    private suspend fun claimAgain(phone: SamsPhone) {
        val invite = UUID.randomUUID().toString().take(10)
        phone.guests.accept(
            InviteLink.parse(
                URI(
                    "ovenlight://join?app=recipes&control=https%3A%2F%2Fcontrolplane.tailscale.com&host=$appHost&invite=$invite" +
                        "&key=" + "tskey-auth-" + "kGuest2-NotReal" + "&name=Recipe+Box&owner=Riley&to=Sam&v=1",
                ),
                allowLocalHTTP = false,
            ),
        )
        assertEquals("the claim didn't land", JoinPhase.Joined(phone.app.id), phone.guests.phases.value[invite])
    }

    /**
     * A claim of an app already here makes its push key anew, which its next registration
     * carries, once its copy and what the mailbox staged for it are gone: from then on the
     * connector's revocations reach only the new key's slot. A record sealed to the old key,
     * as a wake held back since the owner removed the person brings, opens nowhere.
     */
    @Test
    fun testAClaimOfAnAppAlreadyHereWipesItsCopyBeforeItsNewKey() = runTest {
        var watching = false
        var left: Boolean? = null
        lateinit var c: Claiming
        c = claiming(FlakySeal().apply { sealing = { if (watching) left = shared.exists(c.app.dataStoreID) || c.mailbox.hasStaged(c.app.dataStoreID) } })
        val id = c.app.dataStoreID
        val old = c.keys.key(appHost, owner = false, create = true)!!
        c.serve(old, seq = 1)
        assertEquals(Mailbox.Outcome.Updated, c.refresh.fetch(c.app))
        c.serve(old, seq = 2)
        assertEquals(Mailbox.Outcome.Staged, c.mailbox.refresh(c.refresh.target(c.app)!!, unlocked = false))
        watching = true

        claimAgain(c.phone)
        assertEquals("the copy was still here as its key was made anew", false, left)
        val fresh = c.keys.key(appHost, owner = false, create = false)!!
        assertFalse(fresh.contentEquals(old))
        assertFalse(shared.exists(id))
        assertFalse(c.mailbox.hasStaged(id))
        assertEquals(c.keys.publicKey(fresh), Json.parseToJsonElement(c.push.due(c.app)!!.first).jsonObject.getValue("key").jsonPrimitive.content)
        val removed = c.sealing.seal(remade("removed", c.made(3), seq = 3, host = appHost), old)
        assertEquals("sealed to the old key", Mailbox.Outcome.Failed, c.mailbox.revoke(removed, c.refresh.target(c.app)!!))
    }

    /**
     * A mailbox fetch that read the app's old key before a claim made it anew, and goes on only
     * once the claim has landed, never begins: the key is read inside the fetch, so the claim
     * waits for it. One that began under the old key after the wipe would bring the old copy back.
     */
    @Test
    fun testAMailboxFetchUnderTheOldKeyBringsNoCopyBackAfterAClaim() = runTest {
        val c = claiming(refetch = false)
        val id = c.app.dataStoreID
        c.serve(c.keys.key(appHost, owner = false, create = true)!!)
        val read = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        c.reading = {
            c.reading = null
            read.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        val fetching = backgroundScope.async { c.refresh.fetch(c.app) }
        until("the fetch read its key") { read.count == 0L }
        val registered = KeepWarmSession.fetches[id] != null
        val claim = backgroundScope.async { claimAgain(c.phone) }
        until("the claim stopped the fetch") { claim.isCompleted || registered && KeepWarmSession.fetches[id] == null }
        release.countDown()
        until("the claim and the fetch ended") { claim.isCompleted && fetching.isCompleted }
        claim.await()
        assertNull("a fetch began under the old key", fetching.await())
        assertFalse("the old copy came back", shared.exists(id))
    }

    /**
     * A mailbox fetch under the old key, already under way when a claim makes the key anew and
     * past its last check for cancellation, ends before the claim deletes the copies: nothing
     * it brings, the copy or, while locked, what it stages, comes after the wipe.
     */
    @Test
    fun testAMailboxFetchStartedBeforeTheBlockWritesNoCopyAfterTheWipe() = runTest {
        for (unlocked in listOf(true, false)) {
            val c = claiming()
            val id = c.app.dataStoreID
            c.serve(c.keys.key(appHost, owner = false, create = true)!!)
            val target = c.refresh.target(c.app)!!
            // Once let go it brings its copy, canceled or not.
            val asked = CountDownLatch(1)
            val release = CountDownLatch(1)
            val fetching = backgroundScope.async {
                KeepWarmSession.fetch(id, backgroundScope) {
                    withContext(NonCancellable) {
                        asked.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        c.mailbox.refresh(target, unlocked)
                    }
                }
            }
            until("the fetch under way began") { asked.count == 0L }
            val claim = backgroundScope.async { claimAgain(c.phone) }
            until("the claim stopped the fetch") { claim.isCompleted || KeepWarmSession.fetches[id] == null }
            release.countDown()
            until("the claim and the fetch ended") { claim.isCompleted && fetching.isCompleted }
            claim.await()
            assertFalse("unlocked $unlocked: a copy came in after the wipe", shared.exists(id))
            assertEquals("unlocked $unlocked: something was staged after the wipe", emptyList<String>(), File(c.folder, "staged").list().orEmpty().toList())
        }
    }

    /**
     * A wake's `removed` sealed to an app's old key, waiting for a copy on screen to close while a
     * claim of the app makes the key anew, lands only after the claim: it ends nothing, and the
     * app and its new key stay.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testARemovedFetchedUnderTheOldKeyAfterAClaimEndsNothing() = runTest {
        val c = claiming(refetch = false)
        val id = c.app.dataStoreID
        val old = c.keys.key(appHost, owner = false, create = true)!!
        saveCopy(recipeBox, shared, id)
        val page = KeepWarmSession(c.app, { null }, backgroundScope)
        assertNotNull(page.open(c.app.name))
        val removed = c.sealing.seal(remade("removed", c.made(7), seq = 7, host = appHost), old)
        val closing = CompletableDeferred<Unit>()
        c.closing = { closing.complete(Unit) }
        val revoking = backgroundScope.async { c.refresh.revoke(removed) }
        until("the revocation closed the copy") { closing.isCompleted }
        claimAgain(c.phone)
        page.close()
        until("the revocation ended") { revoking.isCompleted }
        assertEquals("the record sealed to the old key wasn't taken", Mailbox.Outcome.Removed, revoking.await())
        runCurrent()
        assertEquals("the app just claimed again went", listOf(c.app.id), c.phone.registry.apps.map { it.id })
        assertNull("something says access ended", c.phone.guests.notice.value)
        assertFalse("the claim kept the old key", c.keys.key(appHost, owner = false, create = false)!!.contentEquals(old))
    }

    /** A copy that would open while a claim's wipe waits for the fetch under way shows nothing: the copy is about to go under it. */
    @Test
    fun testACopyThatWouldOpenWhileAWipeWaitsShowsNothing() = runTest {
        val c = claiming(refetch = false)
        val id = c.app.dataStoreID
        c.keys.key(appHost, owner = false, create = true)!!
        saveCopy(recipeBox, shared, id)
        // A fetch under way that ends only once let go, so the claim's wipe waits for it.
        val asked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val under = backgroundScope.async {
            KeepWarmSession.fetch(id, backgroundScope) {
                withContext(NonCancellable) {
                    asked.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            }
        }
        until("the fetch under way began") { asked.count == 0L }
        val claim = backgroundScope.async { claimAgain(c.phone) }
        until("the claim stopped the fetch") { claim.isCompleted || KeepWarmSession.fetches[id] == null }
        val page = KeepWarmSession(c.app, { null }, backgroundScope)
        assertNull("a copy opened while the wipe waited", page.open(c.app.name))
        page.close()
        release.countDown()
        until("the claim and the fetch ended") { claim.isCompleted && under.isCompleted }
        claim.await()
    }

    /**
     * A copy on screen closes before a key made anew takes it, and only then, so the live
     * page stays, and the app asks its computer for a new copy at once, as after a move
     * (KeepWarmSession.dropCopy), though a look asked a moment ago.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testAWipeForANewKeyClosesTheCopyOnScreenAndBringsANewOne() = runTest {
        val c = claiming()
        val app = c.app
        val id = app.dataStoreID
        val makeSession = c.phone.nodes.copySession(app)!!
        c.phone.copy = mapOf("/__ovenlight/copy" to FetchResponse(200, manifest(recipeBox, made = c.made(1)))) +
            recipeBox.associate { "/__ovenlight/copy/" + sha(it.body) to FetchResponse(200, it.body.toByteArray()) }
        KeepWarmSession.refreshIfDue(app, makeSession, backgroundScope, afterLook = true)
        advanceTimeBy(KeepWarm.settle.inWholeMilliseconds + 1)
        // It fetches off the test's thread.
        KeepWarmSession.fetches[id]?.join()
        assertTrue("the look's fetch brought no copy", shared.exists(id))
        val closed = mutableListOf<List<UUID>>()
        val remove: (UUID) -> Unit = { shared.remove(it) }
        KeepWarmSession.wipe(listOf(app), { closed += it.map(WebApp::id) }, remove, { makeSession }, backgroundScope) {}
        assertEquals("the live page closed", emptyList<List<UUID>>(), closed)
        assertFalse(shared.exists(id))
        assertNotNull("no new copy was asked for", KeepWarmSession.fetches[id])
        KeepWarmSession.removing(id) {}

        saveCopy(recipeBox, shared, id)
        val page = KeepWarmSession(app, { null }, this).also { c.phone.page = it }
        assertNotNull(page.open(app.name))
        KeepWarmSession.wipe(listOf(app), { apps ->
            closed += apps.map(WebApp::id)
            page.close()
        }, remove, { makeSession }, backgroundScope) {}
        assertEquals("the copy on screen stayed", listOf(listOf(app.id)), closed)
        assertFalse(shared.exists(id))
        assertNotNull("no new copy was asked for once the copy closed", KeepWarmSession.fetches[id])
        KeepWarmSession.removing(id) {}
    }

    /**
     * A key made anew takes only the copies: the app keeps its data store, where its page keeps
     * what it saved, and whom this phone was last taken for, which keeps anyone else's copy out.
     */
    @Test
    fun testANewKeyKeepsTheAppsDataStoreAndPerson() = runTest {
        var watching = false
        var person: String? = null
        lateinit var c: Claiming
        c = claiming(FlakySeal().apply { sealing = { if (watching) person = shared.person(c.app.dataStoreID) } })
        val id = c.app.dataStoreID
        c.keys.key(appHost, owner = false, create = true)!!
        saveCopy(recipeBox, shared, id)
        assertEquals("guest:p-sam", shared.person(id))
        watching = true
        claimAgain(c.phone)
        assertFalse(shared.exists(id))
        assertEquals(listOf(id), c.phone.registry.apps.map { it.dataStoreID })
        assertEquals("whom the phone was taken for, as its key was made anew", "guest:p-sam", person)
    }

    /** Every app at a host shares its push key, so a key made anew takes the copy of each, not only the one claimed. */
    @Test
    fun testEveryAppAtTheHostLosesItsCopyWithTheHostsKey() = runTest {
        var twin: WebApp? = null
        val c = claiming(apps = { it + listOfNotNull(twin) })
        val other = c.app.copy(id = UUID.randomUUID(), dataStoreID = UUID.randomUUID(), slug = "recipes-two").also { twin = it }
        c.keys.key(appHost, owner = false, create = true)!!
        for (id in listOf(c.app.dataStoreID, other.dataStoreID)) saveCopy(recipeBox, shared, id)
        claimAgain(c.phone)
        assertFalse(shared.exists(c.app.dataStoreID))
        assertFalse("the other app's copy outlived the host's key", shared.exists(other.dataStoreID))
    }

    /** A new key that can't be kept leaves no key: the old one goes with the copies, and the next registration makes one (PushRegistration.due). */
    @Test
    fun testANewKeyThatCantBeKeptLeavesNoCopyUnderAnyKey() = runTest {
        val seal = FlakySeal()
        val c = claiming(seal)
        val old = c.keys.key(appHost, owner = false, create = true)!!
        saveCopy(recipeBox, shared, c.app.dataStoreID)
        seal.sealFailure = passingRefusal()
        claimAgain(c.phone)
        assertFalse(shared.exists(c.app.dataStoreID))
        assertNull("the old key stayed", c.keys.key(appHost, owner = false, create = false))
        seal.sealFailure = null
        assertFalse(c.keys.key(appHost, owner = false, create = true)!!.contentEquals(old))
    }

    /** A saved key that won't open as a claim makes it anew, even in a way that may pass, still goes with the copies, as a key that opens does. */
    @Test
    fun testAKeyThatCantBeReadAtTheClaimStillGoesWithTheCopies() = runTest {
        val seal = FlakySeal()
        val c = claiming(seal)
        c.keys.key(appHost, owner = false, create = true)!!
        saveCopy(recipeBox, shared, c.app.dataStoreID)
        seal.failure = passingRefusal()
        seal.sealFailure = passingRefusal()
        assertNull("the key still opens", c.keys.key(appHost, owner = false, create = false))
        claimAgain(c.phone)
        assertFalse("the copy outlived its key", shared.exists(c.app.dataStoreID))
        assertFalse("the key that won't open stayed", c.keys.has(appHost))
    }

    /**
     * Only a key made anew wipes: none goes as a key is first made, with the Keystore key that
     * seals it, as it's relabeled (an owner's), while Keystore refuses in a way that may pass,
     * as the next launch finds it, or as a starter's app registers.
     */
    @Test
    fun testARegistrationThatFindsItsKeyMakesNoWipe() = runTest {
        val seal = object : KeySeal(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()) {
            var missing = true
            var failure: Exception? = null

            override fun seal(plain: ByteArray, name: String): ByteArray = if (missing) throw MissingKeyException() else super.seal(plain, name)

            override fun open(sealed: ByteArray, name: String): ByteArray = failure?.let { throw it } ?: super.open(sealed, name)

            override fun newKey() {
                missing = false
                super.newKey()
            }
        }
        val c = claiming(seal)
        val id = c.app.dataStoreID
        val wiped = mutableListOf<Set<String>>()
        val lost: (Set<String>) -> Unit = { wiped += it }
        c.keys.lost = lost
        saveCopy(recipeBox, shared, id)
        assertNotNull("the key's first registration", c.push.due(c.app))
        c.keys.key(appHost, owner = true, create = false)
        c.keys.key(appHost, owner = false, create = false)
        seal.failure = passingRefusal()
        assertNull("a refusal that may pass", c.keys.key(appHost, owner = false, create = true))
        seal.failure = null
        val later = PushKeys(File(c.folder, "push-keys.json"), seal, c.sealing, launch = "later").also { it.lost = lost }
        assertNotNull("the next launch", later.key(appHost, owner = false, create = false))
        val starter = c.phone.registry.addShared(
            "Notes", "notes.tailabc123.ts.net", "notes", c.app.membershipID!!, "Riley", starterExpires = Instant.now().plusSeconds(3600), starterInvite = "i1",
        )!!
        saveCopy(recipeBox, shared, starter.dataStoreID)
        assertNotNull("the starter's registration", c.push.due(starter))
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList<Set<String>>(), wiped)
        assertTrue(shared.exists(id))
        assertTrue(shared.exists(starter.dataStoreID))
    }

    /**
     * Android only: a push key found broken for good, as one the Keystore key that sealed it no
     * longer opens, takes its app's copy before a new key takes its place: no revocation can
     * reach a copy sealed to it. It goes with the copy, so it's found broken once.
     */
    @Test
    fun testABrokenPushKeyWipesTheCopyBeforeItsReplacement() = runTest {
        val c = claiming()
        val id = c.app.dataStoreID
        val file = File(c.folder, "push-keys.json")
        val old = c.keys.key(appHost, owner = false, create = true)!!
        saveCopy(recipeBox, shared, id)
        var left: Boolean? = null
        val replaced = PushKeys(file, FlakySeal().apply { sealing = { left = shared.exists(id) } }, c.sealing).also { it.lost = c.refresh::lost }
            .key(appHost, owner = false, create = true)!!
        assertEquals("the copy was still here as its key was replaced", false, left)
        assertFalse(shared.exists(id))
        assertFalse(replaced.contentEquals(old))

        val wiped = mutableListOf<Set<String>>()
        val broken = PushKeys(file, KeySeal.random(), c.sealing).also { it.lost = { hosts -> wiped += hosts; c.refresh.lost(hosts) } }
        saveCopy(recipeBox, shared, id)
        assertNull(broken.key(appHost, owner = false, create = false))
        assertFalse("a mailbox read left the copy", shared.exists(id))
        until("the app asked its computer for a new copy") { KeepWarmSession.fetches[id] != null }
        assertNull(broken.key(appHost, owner = false, create = false))
        assertEquals("the broken key was found again", listOf(setOf(appHost)), wiped)
        KeepWarmSession.removing(id) {}
    }

    /**
     * Android only: a new Keystore key, made as the one before refuses for good, leaves every
     * push key it sealed unopenable, so every app with one loses its copy as it's made.
     */
    @Test
    fun testANewSealingKeyWipesEveryAppsCopyAsItsKeyIsReplaced() = runTest {
        val seal = object : KeySeal(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()) {
            var gone = false

            override fun seal(plain: ByteArray, name: String): ByteArray = if (gone) throw MissingKeyException() else super.seal(plain, name)

            override fun newKey() {
                gone = false
                super.newKey()
            }
        }
        var notes: WebApp? = null
        val c = claiming(seal, apps = { it + listOfNotNull(notes) })
        val other = c.app.copy(id = UUID.randomUUID(), dataStoreID = UUID.randomUUID(), startURL = URI("https://notes.tailabc123.ts.net/"), slug = "notes")
            .also { notes = it }
        for (app in listOf(c.app, other)) {
            c.keys.key(app.host, owner = false, create = true)!!
            saveCopy(recipeBox, shared, app.dataStoreID)
        }
        seal.gone = true
        assertNotNull("a third app's first key", c.keys.key("pantry.tailabc123.ts.net", owner = false, create = true))
        assertFalse(shared.exists(c.app.dataStoreID))
        assertFalse("another app's copy outlived its key", shared.exists(other.dataStoreID))
    }

    /** The owner's nodes, whose computers serve [apps], each with a copy an hour old, so due for a new one. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.ownerServing(apps: List<WebApp>, clients: FakeClients): NodeManager {
        val folder = Files.createTempDirectory("nodes").toFile().also(roots::add)
        val nodes = NodeManager(
            clients, MemoryStore(), MembershipStore(File(folder, "Ovenlight").apply { mkdirs() }), File(folder, "tailscale"),
            backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, {},
        )
        for (app in apps) {
            saveCopy(recipeBox, shared, app.dataStoreID, fetched = Instant.now() - 1.hours.toJavaDuration())
            clients.pages["https://${app.host}/.well-known/ovenlight.json"] = FetchResponse(200, """{"name":"${app.name}","version":1}""".toByteArray())
        }
        nodes.appsForCopies = { apps }
        val peers = apps.mapIndexed { i, app -> """"k$i":{"HostName":"${app.host.substringBefore('.')}","DNSName":"${app.host}.","OS":"linux","Online":true,"UserID":1}""" }
        clients.status[Membership.ownerID] = status(
            "Running", self = """"Self":{"HostName":"phone","DNSName":"pixel-ab12.tailabc123.ts.net.","OS":"android","Online":true,"UserID":1},""",
            peers = peers.joinToString(","),
        )
        return nodes
    }
}
