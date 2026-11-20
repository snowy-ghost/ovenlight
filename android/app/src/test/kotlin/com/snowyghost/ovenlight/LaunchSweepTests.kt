package com.snowyghost.ovenlight

import java.io.File
import java.io.RandomAccessFile
import java.lang.management.ManagementFactory
import java.net.URI
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Each store Ovenlight reads as it starts, with hostile values written straight into it: the load
 * returns, the hostile record goes or is reset while the rest stay, the work that reads it at
 * launch runs, and a save heals the store. Each case's work takes under [BOUND_MS] of its
 * thread's CPU time, which a loaded computer doesn't stretch as it stretches the wall clock.
 * Every store swept is listed in launch-sweep-census.txt, which android/e2e/seeded-launch.sh
 * reads too.
 */
class LaunchSweepTests {
    @get:Rule
    val temp = TemporaryFolder()

    private val seal = KeySeal.random()
    private val sealing = FakeSealing()
    private val keys by lazy { PushKeys(File(temp.root, "push-keys.json"), seal, sealing) }
    private val chores = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)

    /** One case, named in any failure: nothing escapes it, and its work ends inside the bound. */
    private inline fun <T> case(label: String, work: () -> T): T {
        val threads = ManagementFactory.getThreadMXBean()
        val start = threads.currentThreadCpuTime
        val result = try {
            work()
        } catch (e: Throwable) {
            throw AssertionError("$label: $e", e)
        }
        assertTrue("$label took too long", (threads.currentThreadCpuTime - start) / 1_000_000 < BOUND_MS)
        return result
    }

    @Test
    fun testSavedListsLoadOverHostileFiles() {
        val invite = InviteLink(URI("https://controlplane.tailscale.com"), "tskey-1", "Riley", "echo", "inv1", "echo.t.ts.net", "Echo", "Sam")
        sweepList("apps.json", chores, WebApp.serializer())
        sweepList("memberships.json", Membership(invite), Membership.serializer())
        sweepList("dismissed-hosts.json", "guide.t.ts.net", String.serializer())
    }

    /** [testSavedListsLoadOverHostileFiles] for one list, saved as [name] holding [good]. */
    private fun <E> sweepList(name: String, good: E, serializer: KSerializer<E>) {
        swept("file files/Ovenlight/$name")
        val dir = File(temp.root, "Ovenlight").apply { mkdirs() }
        val file = File(dir, name)
        val saved = ovenlightJSON.encodeToString(serializer, good)
        for (value in VALUES) {
            file.writeText("""[$saved,$value,{"kind":"future","n":$value}]""")
            val list = SavedList(file, serializer, name)
            val loaded = case("$name holding ${value.take(40)}") { list.load() }
            assertEquals("$name: the good entry stays", good, loaded?.first())
            assertTrue("$name saves over ${value.take(40)}", list.save(loaded!!))
            assertEquals("$name: a save and reload holds", loaded, SavedList(file, serializer, name).load())
        }
        val half = "[$saved,$saved]".let { it.take(it.length / 2) }
        val damaged = DAMAGED + listOf(half.toByteArray(), "[${List(100_000) { saved }.joinToString(",")}]".toByteArray())
        for ((i, bytes) in damaged.withIndex()) {
            file.writeBytes(bytes)
            case("$name damaged $i") {
                SavedList(file, serializer, name).load()
                offlineRegistry(dir)
                MembershipStore(dir)
            }
        }
        sparse(file)
        val list = SavedList(file, serializer, name)
        assertEquals("$name past the cap", null, case("$name past the cap") { list.load() })
        assertTrue(list.loadFailed)
        case("the launch over $name past the cap") { assertTrue(offlineRegistry(dir).loadFailed || MembershipStore(dir).loadFailed) }
        file.delete()
    }

    /**
     * A seq outside the relay's goes back to 0 as the binding loads, and one inside loads as
     * saved: the next PUT goes one above either.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testThePushBindingSeqResetsOnLoad() = runTest {
        swept("file no_backup/Ovenlight/push-binding.json")
        val relay = FakeRelay()
        val push = PushRegistration(
            keys, MemoryStore(), nodes(), backgroundScope, FakeNotices(), FakeAddress(), { emptyList() },
            io = StandardTestDispatcher(testScheduler), relaySession = relay.session,
        )
        relay.challenge = { backgroundScope.launch { push.answerClaim(it) } }
        keys.key(chores.host, owner = true, create = true)!!
        push.replied(chores.host, push = true, notifies = true)
        runCurrent()
        val top = PushRegistration.SEQS.last
        for ((saved, loads) in listOf(-1L to 0L, Long.MIN_VALUE to 0L, Long.MAX_VALUE to 0L, top + 1 to 0L, 0L to 0L, 41L to 41L, top - 1 to top - 1)) {
            keys.bind(keys.binding().getOrThrow()!!.copy(seq = saved, grants = emptyList()))
            val loaded = case("a saved seq of $saved") { PushKeys(File(temp.root, "push-keys.json"), seal, sealing).binding().getOrThrow()!!.seq }
            assertEquals("a saved seq of $saved", loads, loaded)
            push.updateGrants()
            runCurrent()
            assertEquals("the PUT after a saved seq of $saved", JsonPrimitive(loads + 1), relay.puts.last()["seq"])
        }
    }

    @Test
    fun testTheRememberedPilotLightLoadsOverHostileValues() = runTest {
        swept("pref settings/${PilotLightStore.ACTIVE_KEY}")
        val now = Instant.ofEpochSecond(1_760_000_000)
        val kept = "kept.t.ts.net=${now.epochSecond + 86_400}=p"
        val expiries = listOf("0", "-1", "2147483647", "9223372036854775807", "-9223372036854775808", "9223372036854775808", "253402300800", "-62167305601", "1e999", "", "x")
        val entries = expiries.map { "hostile.t.ts.net=$it=q" } + listOf("hostile.t.ts.net", "=", "==", "a".repeat(4 shl 20))
        for (entry in entries) {
            val preferences = MemoryStore().apply { putString(PilotLightStore.ACTIVE_KEY, "$entry $kept") }
            val store = case("remembered ${entry.take(40)}") {
                PilotLightStore(preferences, FakeComputers(), makeBilling = { error("no billing") }, scope = backgroundScope, clock = { now })
            }
            val states = store.computerStates.value
            assertTrue("the one beside ${entry.take(40)}", (states["kept.t.ts.net"] as PilotLightComputer.Status).status.active)
            for (state in states.values) {
                assertTrue(entry.take(40), ((state as PilotLightComputer.Status).status.expires ?: now).epochSecond in AdminAPI.EPOCH_SECONDS)
            }
        }
    }

    /** Counts a computer answers past any it keeps read as the most, a sum of two among them, and honest ones as sent. */
    @Test
    fun testPilotLightCountsClampOnDecode() {
        val max = PilotLightStatus.AppCounts.MAX_COUNT.toInt()
        for ((sent, read) in listOf("9223372036854775807" to max, "-9223372036854775808" to 0, "2147483648" to max, "-1" to 0, "1000001" to max, "3" to 3)) {
            val answer = """{"active":false,"sleepPhoneLimit":$sent,"apps":[{"slug":"notes","refused":$sent,"phoneLimit":$sent,"missing":$sent,"old":$sent,"copiesOff":$sent}]}"""
            val status = case("counts of $sent") { PilotLightStatus.decode(answer.toByteArray()) }
            val counts = status.apps.single()
            assertEquals(sent, List(5) { read } + read, listOf(counts.refused, counts.phoneLimit, counts.missing, counts.old, counts.copiesOff, status.sleepPhoneLimit))
            if (read > 0) counts.copy(refused = 0).let { missed ->
                val line = PilotLightCard.line(mapOf("mac.t.ts.net" to PilotLightComputer.Status(status.copy(apps = listOf(missed))))) { slug, _ -> slug }
                assertEquals(sent, PilotLightCopy.cardMissed("notes", read + read), line)
            }
        }
    }

    @Test
    fun testTheLockLoadsOverHostileValues() {
        swept("pref settings/${LockManager.BACKGROUNDED_AT_KEY}")
        swept("pref settings/${LockManager.LOCK_AFTER_KEY}")
        val backgrounded = listOf("0 -9223372036854775808", "0 9223372036854775807", "0 1e999", "0 ", "0", "", "x y", "2147483647 1", "-2147483648 1", "0 1 2", "0 " + "9".repeat(4 shl 20))
        for (saved in backgrounded) {
            val store = MemoryStore().apply { putString(LockManager.BACKGROUNDED_AT_KEY, saved) }
            val lock = case("backgrounded at ${saved.take(40)}") { LockManager(store, now = { 1_000_000L }) }
            assertTrue("locked over ${saved.take(40)}", lock.isLocked.value)
            case("the return over ${saved.take(40)}") { lock.willBecomeActive() }
        }
        for (after in listOf(Int.MIN_VALUE, -1, 0, Int.MAX_VALUE - 1)) {
            val store = MemoryStore().apply {
                putInt(LockManager.LOCK_AFTER_KEY, after)
                putString(LockManager.BACKGROUNDED_AT_KEY, "0 0")
            }
            val lock = case("lock after $after") { LockManager(store, now = { 1_000_000L }) }
            assertEquals("lock after $after", after < Int.MAX_VALUE - 1, lock.isLocked.value)
        }
    }

    @Test
    fun testTheMailboxLedgerLoadsOverHostileFiles() {
        swept("file no_backup/Ovenlight/mailbox.json")
        val file = File(temp.root, "mailbox.json")
        for (value in VALUES) {
            file.writeText("""{"kept":{"seq":5},"hostile":{"seq":$value,"etag":$value,"store":$value}}""")
            val read = case("a ledger holding ${value.take(40)}") { MailboxLedger(file).read() }
            // One that reads but doesn't decode starts over (MailboxLedger.read).
            assertNotNull(value.take(40), read)
            MailboxLedger(file).set(MailboxLedger.Record(6), "kept")
            assertEquals("the ledger heals", 6L, MailboxLedger(file).read()?.get("kept")?.seq)
        }
        for ((i, bytes) in DAMAGED.withIndex()) {
            file.writeBytes(bytes)
            assertEquals("damaged $i starts over", emptyMap<String, MailboxLedger.Record>(), case("damaged ledger $i") { MailboxLedger(file).read() })
        }
        file.delete()
        sparse(file)
        assertEquals("one past the cap can't be read", null, case("a ledger over the cap") { MailboxLedger(file).read() })
        // As an honest writer left it, it reads as before.
        file.delete()
        file.writeText("""{"a":{"seq":9007199254740991,"etag":"e","store":"${UUID(0, 1)}"}}""")
        assertEquals(mapOf("a" to MailboxLedger.Record(9007199254740991, "e", UUID(0, 1).toString())), MailboxLedger(file).read())
    }

    /**
     * Copies whose dates or person record are hostile open as a copy or none, warm
     * runs over them, the copy beside stays, and an expired one still goes.
     */
    @Test
    fun testCopiesLoadOverHostileFiles() {
        swept("file no_backup/Ovenlight/copies/*/copy.json")
        swept("file no_backup/Ovenlight/people/*")
        val root = File(temp.root, "Ovenlight/copies")
        val store = CopyStore(root, seal)
        fun manifest(made: String) = """{"version":1,"made":$made,"whoami":{"userId":"guest:p-sam"},"entries":[]}"""
        val now = Instant.now()
        val (expired, good) = UUID.randomUUID() to UUID.randomUUID()
        store.commit(manifest("\"2026-10-01T14:02:07Z\"").toByteArray(), now.minusSeconds(40 * 86_400), expired)
        store.commit(manifest("\"2026-10-01T14:02:07Z\"").toByteArray(), now, good)
        val dates = listOf("\"0000-01-01T00:00:00Z\"", "\"+10000-01-01T00:00:00Z\"", "\"-999999999-01-01T00:00:00Z\"", "\"+1000000000-01-01T00:00:00Z\"", "\"\"", "null", "{}") + NUMBERS
        val plains = dates.map { """{"fetched":$it,"manifest":${manifest(it)}}""".toByteArray() } + DAMAGED
        val hostile = plains.mapIndexed { i, plain ->
            UUID.randomUUID().also { id ->
                val folder = store.directory(id).apply { mkdirs() }
                File(folder, "copy.json").writeBytes(seal.seal(plain, "${folder.name}/copy.json"))
                File(root.parentFile, "people").resolve(folder.name).writeBytes(DAMAGED[i % DAMAGED.size])
            }
        }
        // Stamped on java.time's clock, as saveCopy stamps a copy, since warm ages a store by its files' times too.
        root.walk().forEach { it.setLastModified(now.toEpochMilli()) }
        case("warm over hostile copies") { store.warm(now) }
        for ((i, id) in hostile.withIndex()) {
            case("hostile copy $i") {
                store.copy(id, now)
                store.readStamp(id, now)
            }
        }
        assertFalse("an expired copy goes", store.exists(expired))
        assertNotNull("the copy beside stays", store.copy(good, now))
    }

    /** A node pin absent since before any clock a phone keeps reads as long gone, and an honest one as before. */
    @Test
    fun testNodePinsLoadOverHostileValues() = runTest {
        swept("pref settings/${PushRegistration.PINS_KEY}")
        val now = Instant.ofEpochSecond(1_760_000_000)
        val status = TailnetStatus.decode("""{"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"example.ts.net"},"Self":{"DNSName":"phone.example.ts.net.","Online":true},"Peer":{}}""")!!
        val ms = now.toEpochMilli()
        for ((since, drops) in listOf(Long.MIN_VALUE to true, -1L to true, Long.MAX_VALUE to false, ms - 60_000 to false, ms - NodePins.HOLD to true, 0L to true)) {
            keys.key(chores.host, owner = true, create = true)!!
            val preferences = MemoryStore().apply { putString(PushRegistration.PINS_KEY, """{"${chores.host}":{"id":"n1","absentSince":$since}}""") }
            val push = PushRegistration(keys, preferences, nodes(), CoroutineScope(Dispatchers.Unconfined), FakeNotices(), FakeAddress(), { emptyList() }, now = { now }, io = Dispatchers.Unconfined)
            val wiped = mutableListOf<String>()
            case("a pin absent since $since") { push.followNodes(status, listOf(chores), { app, rekey -> wiped += app.host; rekey() }) }
            assertEquals("a pin absent since $since", if (drops) listOf(chores.host) else emptyList(), wiped)
        }
    }

    private fun nodes() = NodeManager(
        FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
        CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
    )

    /** A file past the 2 GB a ByteArray holds, made sparse, so it takes no room on disk. */
    private fun sparse(file: File) = RandomAccessFile(file, "rw").use { it.setLength(3L shl 30) }

    companion object {
        const val BOUND_MS = 10_000L

        private val census = LaunchSweepTests::class.java.getResource("/launch-sweep-census.txt")!!.readText().lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .associate { line -> line.split(' ', limit = 3).let { "${it[0]} ${it[1]}" to it[2] } }

        /** A store this sweep writes into, which the census must list as swept. */
        fun swept(store: String) = assertEquals("$store in launch-sweep-census.txt", "swept", census[store])

        val NUMBERS = listOf(
            "0", "-1", "2147483647", "-2147483648", "9223372036854775807", "-9223372036854775808", "9007199254740993",
            "18446744073709551616", "-1e999", "1e999", "-0.0", "1e308",
        )

        /** Numbers, wrong types and a 4 MB string, for any one value in a JSON store. */
        val VALUES = NUMBERS + listOf("\"1\"", "{}", "[]", "null", "\"${"a".repeat(4 shl 20)}\"")

        /** Whole files: empty, invalid UTF-8, a duplicated key, and unknown keys. */
        val DAMAGED = listOf(
            ByteArray(0), byteArrayOf(0xC3.toByte(), 0x28), """[{"a":1,"a":2}]""".toByteArray(), """{"version":2,"future":[1]}""".toByteArray(),
        )
    }
}
