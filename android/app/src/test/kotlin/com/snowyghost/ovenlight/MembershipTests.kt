package com.snowyghost.ovenlight

import java.io.File
import java.net.URI
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MembershipTests {
    @get:Rule
    val temp = TemporaryFolder()
    private val dir: File get() = temp.root

    private fun invite(host: String = "echo-board.taildef456.ts.net", id: String = "inv1", control: String = "https://controlplane.tailscale.com") =
        InviteLink(control = URI(control), key = "tskey-$id", owner = "Riley", app = "echo-board", invite = id, host = host, name = "Echo Board", to = "Sam")

    /**
     * iOS also checks here that the file is excluded from backup. Android keeps every file out
     * of backups and device transfer by the manifest's rules, which an instrumented test checks.
     */
    @Test
    fun testPersistsAndReloads() {
        val membership = Membership(invite()).copy(pendingClaims = listOf(PendingClaim(invite(), Instant.ofEpochSecond(1_000))))
        val store = MembershipStore(dir)
        store.upsert(membership)
        store.update(membership.id) { it.copy(joined = true) }

        val reopened = MembershipStore(dir)
        assertEquals(1, reopened.memberships.size)
        assertNotNull(reopened[membership.id]?.hostName)
        assertNotEquals("each membership its own name", membership.hostName, Membership(invite()).hostName)
        assertEquals(true, reopened[membership.id]?.joined)
        assertEquals("tskey-inv1", reopened[membership.id]?.pendingClaims?.first()?.invite?.key)
        assertEquals(
            "another app of the same owner reuses the node",
            membership.id,
            reopened.membership(invite("notes.taildef456.ts.net", id = "inv2"))?.id,
        )
        assertNull("another network", reopened.membership(invite("echo.tail0000.ts.net")))
        assertNull("another control server", reopened.membership(invite(control = "https://headscale.example.com")))
        reopened.delete(membership.id)
        assertEquals(emptyList<Membership>(), MembershipStore(dir).memberships)
    }

    /** A membership saved before the trial mark reads as no trial, and one saved with it keeps it. */
    @Test
    fun testAnOldMembershipIsNoTrial() {
        val old = """{"id":"M1","controlURL":"https://controlplane.tailscale.com","networkDomain":"taildef456.ts.net","joined":true,"hostName":"ovenlight-abc123"}"""
        assertFalse(ovenlightJSON.decodeFromString(Membership.serializer(), old).trial)
        val trial = Membership(invite().copy(isTrial = true))
        assertTrue(ovenlightJSON.decodeFromString(Membership.serializer(), ovenlightJSON.encodeToString(Membership.serializer(), trial)).trial)
        val pending = """{"invite":{"control":"https://controlplane.tailscale.com","key":"k","owner":"Riley","app":"echo-board","invite":"i1","host":"echo-board.taildef456.ts.net","name":"Echo Board","to":"Sam"},"accepted":0}"""
        assertFalse("a claim saved before the mark", ovenlightJSON.decodeFromString(PendingClaim.serializer(), pending).invite.isTrial)
    }

    /** A trial invite marks its membership, and a plain invite accepted later in the same network leaves the mark. */
    @Test
    fun testATrialAcceptMarksTheMembershipAndAPlainOneKeepsIt() {
        val plain = Membership(invite())
        assertFalse(plain.trial)
        val trial = plain.awaiting(invite(id = "inv2").copy(isTrial = true))
        assertTrue(trial.trial)
        assertTrue("a new membership from a trial invite", Membership(invite().copy(isTrial = true)).trial)
        assertTrue(trial.awaiting(invite("notes.taildef456.ts.net", id = "inv3")).trial)
        assertTrue("the same invite again", trial.awaiting(invite(id = "inv2")).trial)
    }

    /** Every app of a trial membership is a trial's, and an app with no membership isn't. */
    @Test
    fun testEveryAppOfATrialMembershipIsATrials() {
        val trial = Membership(invite().copy(isTrial = true))
        val memberships = listOf(Membership(invite()), trial)
        val app = WebApp(name = "Echo Board", startURL = URI("https://echo-board.taildef456.ts.net/"))
        assertTrue(app.copy(membershipID = trial.id).isTrial(memberships))
        assertTrue(app.copy(name = "Notes", startURL = URI("https://notes.taildef456.ts.net/"), membershipID = trial.id).isTrial(memberships))
        assertFalse("another membership's", app.copy(membershipID = memberships[0].id).isTrial(memberships))
        assertFalse("no membership", app.isTrial(memberships))
    }

    @Test
    fun testJoinKeyOnlyUntilJoined() {
        var membership = Membership(invite())
        assertNull(membership.joinKey)
        membership = membership.copy(pendingClaims = listOf(PendingClaim(invite(), Instant.now())))
        assertEquals("tskey-inv1", membership.joinKey)
        membership = membership.copy(joined = true)
        assertNull("a joined node restarts from its state, never the spent key", membership.joinKey)
    }

    @Test
    fun testSharedWebAppSurvivesSaving() {
        val app = WebApp(name = "Coach", startURL = URI("https://coach.tailabc123.ts.net/"))
        assertFalse(app.isShared)
        val shared = app.copy(membershipID = "m1", sharedBy = "Riley")
        val again = ovenlightJSON.decodeFromString(WebApp.serializer(), ovenlightJSON.encodeToString(WebApp.serializer(), shared))
        assertEquals("Riley", again.sharedBy)
        assertTrue(again.isShared && again.hasConnector)
    }

    @Test
    fun testSharedAppsAreAddedOnceAndNeverMergedWithOwnApps() = runTest {
        val registry = offlineRegistry(dir)
        val first = registry.addShared(
            name = "Echo Board", host = "Echo-Board.taildef456.ts.net.", slug = "echo-board", membershipID = "m1", sharedBy = "Riley",
        )!!
        val again = registry.addShared(
            name = "Echo Board", host = "echo-board.taildef456.ts.net", slug = "echo-board", membershipID = "m1", sharedBy = "Riley",
        )!!
        assertEquals(first.id, again.id)
        assertEquals("https://echo-board.taildef456.ts.net/", first.startURL.toString())
        val found = DiscoveredApp("echo-board.taildef456.ts.net", OvenlightManifest(name = "Mine", version = 1))
        registry.mergeDiscovered(listOf(found))
        assertEquals("discovery neither adopts a shared app's tile nor adds one beside it", 1, registry.apps.size)
        assertEquals("Echo Board", registry.apps.firstOrNull { it.isShared }?.name)

        registry.remove(first.id)
        registry.mergeDiscovered(emptyList())
        assertEquals(
            "removing a shared app doesn't dismiss its host",
            "Echo Board",
            registry.addShared(
                name = "Echo Board", host = "echo-board.taildef456.ts.net", slug = "echo-board", membershipID = "m1", sharedBy = "Riley",
            )?.name,
        )
    }

    @Test
    fun testEachClaimGivesTheOwnersAppsTheirCurrentName() {
        val registry = offlineRegistry(dir)
        registry.addShared(name = "Echo Board", host = "echo-board.taildef456.ts.net", slug = "echo-board", membershipID = "m1", sharedBy = "Riley")
        registry.addShared(name = "Notes", host = "notes.tail0000.ts.net", slug = "notes", membershipID = "m2", sharedBy = "Kim")
        registry.addShared(name = "Notes", host = "notes.taildef456.ts.net", slug = "notes", membershipID = "m1", sharedBy = "Riley Q")
        assertEquals("every app of that owner, no one else's", listOf("Riley Q", "Kim", "Riley Q"), registry.apps.map { it.sharedBy })
        assertEquals(listOf("Riley Q", "Kim", "Riley Q"), offlineRegistry(dir).apps.map { it.sharedBy })
    }

    /**
     * tsnet uses a node's auth key only while its state holds no login, so only then does a start
     * register with the invite's key. A state that can't be read may hold one.
     */
    @Test
    fun testOnlyAStateWithNoLoginRegistersWithTheKey() {
        val file = File(dir, "tailscaled.state")
        assertTrue("no state yet", NodeManager.hasNoLogin(dir))
        file.writeText("""{"_machinekey":"AA=="}""")
        assertTrue("started, never logged in", NodeManager.hasNoLogin(dir))
        file.writeText("""{"_machinekey":"AA==","_current-profile":"AA==","_profiles":"AA==","profile-1a2b":"AA=="}""")
        assertFalse("logged in", NodeManager.hasNoLogin(dir))
        file.writeText("not json")
        assertFalse("unreadable", NodeManager.hasNoLogin(dir))
    }

    /** The app a starter copy added takes the claim's names in place of the link's when the claim lands. */
    @Test
    fun testAClaimGivesTheStarterAppItsNames() {
        val registry = offlineRegistry(dir)
        val starter = registry.addShared(
            "Linked", "echo-board.taildef456.ts.net", "linked", "m1", "Riley", dataStoreID = UUID.randomUUID(),
            starterExpires = Instant.now().plusSeconds(3600), starterInvite = "i0",
        )!!
        val claimed = registry.addShared("Echo Board", "echo-board.taildef456.ts.net", "echo-board", "m1", "Riley Q")!!
        assertEquals(starter.id, claimed.id)
        assertEquals(listOf("Echo Board", "echo-board", "Riley Q"), listOf(claimed.name, claimed.slug, claimed.sharedBy))
    }

    /** A starter app keeps what makes it one across a relaunch. */
    @Test
    fun testAStarterAppIsSavedAsOne() {
        val registry = offlineRegistry(dir)
        val starter = registry.addShared(
            "Echo Board", "echo-board.taildef456.ts.net", "echo-board", "m1", "Riley", dataStoreID = UUID.randomUUID(),
            starterExpires = Instant.parse("2026-05-09T06:13:20Z"), starterInvite = "i0",
        )!!
        registry.addShared("Notes", "notes.taildef456.ts.net", "notes", "m1", "Riley")
        val reloaded = offlineRegistry(dir)
        assertEquals(listOf(true, false), reloaded.apps.map { it.isStarter })
        assertEquals(starter, reloaded.apps.first())
        assertTrue(reloaded.readInFull)
    }

    /** The claim landing, for whichever of the host's invites, makes the starter app an app like any other. */
    @Test
    fun testAClaimEndsTheStarter() {
        val registry = offlineRegistry(dir)
        registry.addShared(
            "Echo Board", "echo-board.taildef456.ts.net", "echo-board", "m1", "Riley", dataStoreID = UUID.randomUUID(),
            starterExpires = Instant.now().plusSeconds(3600), starterInvite = "i0",
        )
        val claimed = registry.addShared("Echo Board", "echo-board.taildef456.ts.net", "echo-board", "m1", "Riley")!!
        assertFalse(claimed.isStarter)
        assertNull("no longer the starter of the invite that opened it", claimed.starterInvite)
        val reloaded = offlineRegistry(dir).apps
        assertEquals(listOf(false), reloaded.map { it.isStarter })
        assertEquals(listOf<String?>(null), reloaded.map { it.starterInvite })
    }

    /**
     * The claim starts the starter's app in a fresh data store and drops the starter's, copy and
     * all: whoever relayed the link could have signed what the starter left there.
     */
    @Test
    fun testAClaimStartsTheAppInAFreshDataStore() {
        val discarded = mutableListOf<UUID>()
        val cleared = mutableListOf<UUID>()
        val deleted = mutableListOf<UUID>()
        fun registry() = AppRegistry(
            directory = dir, session = { null }, iconPNG = { null }, scope = CoroutineScope(Dispatchers.Unconfined),
            webData = object : AppRegistry.WebData {
                override fun discard(app: UUID) { discarded += app }
                override suspend fun clear(store: UUID) { cleared += store }
                override suspend fun delete(store: UUID) { deleted += store }
                override suspend fun stores() = emptyList<UUID>()
            },
        )
        val registry = registry()
        val store = UUID.randomUUID()
        val starter = registry.addShared(
            "Echo Board", "echo-board.taildef456.ts.net", "echo-board", "m1", "Riley", dataStoreID = store,
            starterExpires = Instant.now().plusSeconds(3600), starterInvite = "i0",
        )!!
        val claimed = registry.addShared("Echo Board", "echo-board.taildef456.ts.net", "echo-board", "m1", "Riley")!!
        assertEquals(starter.id, claimed.id)
        assertNotEquals(store, claimed.dataStoreID)
        assertEquals(listOf(claimed.dataStoreID), registry().apps.map { it.dataStoreID })
        assertEquals("its page closed first", listOf(starter.id), discarded)
        assertEquals("the starter's store went, its copy with it", listOf(store), cleared)
        assertEquals(listOf(store), deleted)
        assertEquals(
            "a claim again keeps the app's store",
            claimed.dataStoreID, registry.addShared("Echo Board", "echo-board.taildef456.ts.net", "echo-board", "m1", "Riley")?.dataStoreID,
        )
    }

    /**
     * One host belongs to one membership, since push keys, slots and mailbox copies go by host:
     * another membership's link naming it adds nothing, claimed or as a starter.
     */
    @Test
    fun testAHostAnotherMembershipHoldsIsNotAdded() {
        val registry = offlineRegistry(dir)
        registry.addShared("Echo Board", "echo-board.taildef456.ts.net", "echo-board", "m1", "Riley")
        assertNull(registry.addShared("Echo Board", "Echo-Board.taildef456.ts.net.", "echo-board", "m2", "Kim"))
        assertNull(
            registry.addShared(
                "Echo Board", "echo-board.taildef456.ts.net", "echo-board", "m2", "Kim", dataStoreID = UUID.randomUUID(),
                starterExpires = Instant.now().plusSeconds(3600), starterInvite = "i0",
            ),
        )
        assertEquals(listOf<String?>("m1"), registry.apps.map { it.membershipID })
        assertEquals("nor renames the owner", listOf<String?>("Riley"), registry.apps.map { it.sharedBy })
        assertTrue(AppRegistry.isShared(registry.apps, "echo-board.taildef456.ts.net", outside = "m2"))
        assertTrue(AppRegistry.isShared(registry.apps, "echo-board.taildef456.ts.net", outside = null))
        assertFalse(AppRegistry.isShared(registry.apps, "echo-board.taildef456.ts.net", outside = "m1"))
        assertNotNull(registry.addShared("Notes", "notes.taildef456.ts.net", "notes", "m2", "Kim"))
    }
}
