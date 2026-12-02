package com.snowyghost.ovenlight

import java.io.File
import java.net.URI
import java.time.Instant
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestCleanupTests {
    private val echo = "echo-board.taildef456.ts.net"
    private val notes = "notes.taildef456.ts.net"

    private fun membership(id: String, claiming: List<String> = emptyList(), joined: Boolean = true): Membership {
        val m = Membership(
            InviteLink(control = URI("https://c.example"), key = "k", owner = "Riley", app = "a", invite = "i", host = echo, name = "Echo", to = "Sam"),
            id = id,
        )
        return m.copy(
            joined = joined,
            pendingClaims = claiming.mapIndexed { index, host ->
                PendingClaim(
                    InviteLink(
                        control = m.controlURL, key = "k$index", owner = "Riley", app = "a", invite = "i$index",
                        host = host, name = "App", to = "Sam",
                    ),
                    Instant.now(),
                )
            },
        )
    }

    /**
     * A join waiting on a new name, or one that failed, says why on its line in Settings' Shared
     * with You and the launcher's banner, as the join screen's title does, rather than that it's
     * still joining.
     */
    @Test
    fun testAStoppedJoinSaysWhyOnItsLine() {
        assertEquals("Choose another name", JoinPhase.NameTaken("Annie").stopReason("Riley", "Chores"))
        assertEquals("Can’t reach Riley’s Chores", JoinPhase.Failed(JoinError.Network).stopReason("Riley", "Chores"))
        for (phase in listOf(JoinPhase.Joining, JoinPhase.Claiming, JoinPhase.Joined(java.util.UUID.randomUUID()))) {
            assertNull(phase.toString(), phase.stopReason("Riley", "Chores"))
        }
    }

    /** While the name field still holds a taken name, in any case, it says so under the field and Join waits; another name clears it. */
    @Test
    fun testATakenNameMarksTheFieldUntilItChanges() {
        val phase = JoinPhase.NameTaken("Annie")
        assertEquals("Annie", phase.taken(InviteLink.guestName("  Annie ")))
        assertEquals("the connector matches names regardless of case", "Annie", phase.taken("annie"))
        assertEquals("and by its own rule, as the connector will refuse it", "Straße", JoinPhase.NameTaken("Straße").taken("STRAẞE"))
        assertNull("ı is no i to the connector", JoinPhase.NameTaken("Annie").taken("Annıe"))
        assertNull(phase.taken("Annie B"))
        assertNull(phase.taken(null))
        assertNull(JoinPhase.Joining.taken("Annie"))
        assertEquals("Someone already joined as Annie", ConnectionCopy.nameTakenField("Annie"))
    }

    /**
     * An invite borrows a name when its owner has the name of someone whose apps the phone has,
     * compared without case, while those apps come from another network.
     */
    @Test
    fun testAnInviteBorrowsANameOnlyFromAnotherNetwork() {
        val riley = membership("m1")
        fun invite(owner: String = "Riley", control: String = "https://c.example", host: String) =
            InviteLink(control = URI(control), key = "k", owner = owner, app = "notes", invite = "n", host = host, name = "Notes", to = "Sam")
        val elsewhere = "notes.tailevil99.ts.net"
        assertTrue("same name, another network", Claim.borrowsAName(invite(host = elsewhere), listOf("Riley" to riley)))
        assertTrue("same name, another control server", Claim.borrowsAName(invite(control = "https://other.example", host = notes), listOf("Riley" to riley)))
        assertFalse("a second invite from the same network", Claim.borrowsAName(invite(host = notes), listOf("Riley" to riley)))
        assertFalse("another name", Claim.borrowsAName(invite(owner = "Jordan", host = elsewhere), listOf("Riley" to riley)))
        assertFalse("no shares on the phone", Claim.borrowsAName(invite(host = elsewhere), emptyList()))
        assertTrue("case doesn't count", Claim.borrowsAName(invite(owner = "RILEY", host = elsewhere), listOf("riley" to riley)))
        assertTrue("nor a character that doesn't show", Claim.borrowsAName(invite(owner = "Riley\u200B", host = elsewhere), listOf("Riley" to riley)))
        val namesake = membership("m2").copy(networkDomain = "tailevil99.ts.net")
        assertFalse(
            "one share of that name already comes from its network",
            Claim.borrowsAName(invite(host = elsewhere), listOf("Riley" to riley, "Riley" to namesake)),
        )
    }

    private fun app(host: String, membershipID: String?, slug: String? = null) =
        WebApp(name = host, startURL = URI("https://$host/"), membershipID = membershipID, slug = slug)

    @Test
    fun testOrphansHaveNoAppsAndNoInviteWaiting() {
        val memberships = listOf(membership("a"), membership("b", claiming = listOf(notes)), membership("c"))
        val apps = listOf(app(echo, "a"), app("coach.tailabc123.ts.net", null))
        assertEquals(listOf("c"), GuestCleanup.orphans(memberships, apps))
    }

    @Test
    fun testRevokesOnlyClaimedAppsTheConnectorRefused() {
        val m = membership("a", claiming = listOf(notes))
        val apps = listOf(app(echo, "a"), app(notes, "a"), app("other.taildef456.ts.net", "a"), app(echo, "b"))
        val revoked = GuestCleanup.revokedApps(m, apps, notInvited = setOf(echo, notes))
        assertEquals("not the app being claimed, not another membership's", listOf(echo), revoked.map { it.host })
        assertEquals(
            "hosts arrive normalized from the probe",
            0,
            GuestCleanup.revokedApps(m, apps, notInvited = setOf("Echo-Board.taildef456.ts.net")).size,
        )
    }

    @Test
    fun testWhoamiAndClaimAnswers() {
        fun refusal(code: String, words: String = "refused") = """{"error":"$words","code":"$code"}""".toByteArray()
        assertEquals(Reach.Reached, GuestProbe.classify(403, header = "unknown_caller", body = "Unknown caller.".toByteArray()))
        assertEquals(Reach.Reached, GuestProbe.classify(200, body = """{"role":"guest"}""".toByteArray()))
        assertEquals("any answer proves the path", Reach.Reached, GuestProbe.classify(502, body = ByteArray(0)))

        val ok = """{"name":"Sam","userId":"guest:7","app":"echo-board","appName":"Echo Board","owner":"Riley"}""".toByteArray()
        assertEquals(Claim.Step.Claimed(ClaimResponse(app = "echo-board", appName = "Echo Board", owner = "Riley", name = "Sam")), Claim.interpret(200, body = ok))
        assertEquals(
            "the connector hasn't seen the device yet",
            Claim.Step.Retry,
            Claim.interpret(403, header = "unknown_caller", body = "Unknown caller.".toByteArray()),
        )
        assertEquals(Claim.Step.Retry, Claim.interpret(500, body = refusal("internal")))
        assertEquals(Claim.Step.Retry, Claim.interpret(500, body = ByteArray(0)))
        assertEquals(Claim.Step.Retry, Claim.interpret(200, body = "<html>".toByteArray()))

        // Each refusal is named by its code, in the JSON or the header, whatever the words.
        assertEquals(Claim.Step.Failed(JoinError.UsedOnAnotherDevice), Claim.interpret(403, body = refusal("used_elsewhere")))
        assertEquals(Claim.Step.Failed(JoinError.SomeoneElses), Claim.interpret(403, body = refusal("other_person", "not invited: another guest")))
        assertEquals(Claim.Step.Failed(JoinError.NotInvited), Claim.interpret(403, body = refusal("not_invited")))
        assertEquals(Claim.Step.Failed(JoinError.NotInvited), Claim.interpret(400, body = refusal("bad_request")))
        assertEquals(Claim.Step.Failed(JoinError.NotInvited), Claim.interpret(404, header = "not_found", body = "404 page not found".toByteArray()))
        assertEquals(Claim.Step.Retry, Claim.interpret(403, body = refusal("rate_limited", "not invited")))
        assertEquals(Claim.Step.Failed(JoinError.UsedOnAnotherDevice), Claim.interpret(403, header = "used_elsewhere", body = "Refused.".toByteArray()))
        assertEquals(Reach.NotInvited, GuestProbe.classify(403, header = "not_invited", body = "Refused.".toByteArray()))
        assertEquals(Reach.Reached, GuestProbe.classify(403, header = "owner_only", body = "You're not invited.".toByteArray()))

        // Without a code this version knows, nothing ends access or deletes anything, whatever
        // the words say: the answer is an unknown failure, tried again.
        for (words in listOf(
            refusal("from_the_future", "not invited"), """{"error":"not invited"}""".toByteArray(),
            "You're not invited to this app.\n".toByteArray(),
            """{"error":"not invited: this device already belongs to another guest"}""".toByteArray(),
            """{"error":"this invite was already used by another device"}""".toByteArray(),
        )) {
            for (status in listOf(400, 403, 404)) {
                assertEquals("$status ${words.decodeToString()}", Claim.Step.Retry, Claim.interpret(status, body = words))
                assertEquals("$status ${words.decodeToString()}", Reach.Reached, GuestProbe.classify(status, body = words))
            }
        }
        assertEquals(ConnectorError.OwnerOnly, ConnectorError(null, refusal("owner_only")))
        assertEquals("for the owner only", AdminAPI.errorMessage(refusal("owner_only", "for the owner only")))

        val request = Claim.request(
            InviteLink(control = URI("https://c.example"), key = "tskey-1", owner = "R", app = "a", invite = "i", host = echo, name = "E", to = ""),
        )
        assertEquals("https://$echo/__ovenlight/claim", request.url.toString())
        assertEquals("POST", request.method)
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        assertEquals(mapOf("key" to "tskey-1"), ovenlightJSON.decodeFromString<Map<String, String>>(body))
    }

    @Test
    fun testAGroupClaimSendsTheTypedName() {
        val invite = InviteLink(control = URI("https://c.example"), key = "tskey-1", owner = "R", app = "a", invite = "i", host = echo, name = "E", to = "", group = true)
        fun body(request: okhttp3.Request) = ovenlightJSON.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).toString()
        assertEquals("""{"key":"tskey-1","waited":5400,"name":"Annie"}""", body(Claim.request(invite, echo, waited = 5400, name = "Annie")))
        assertEquals("""{"key":"tskey-1"}""", body(Claim.request(invite, echo)))
    }

    /**
     * Every group link asks a name, starting with the one this phone has with its owner: the
     * connector uses it only for a phone with no person there. An invite's `to` names no one
     * until its claim lands.
     */
    @Test
    fun testAGroupLinkAlwaysAsksANameStartingWithTheOneThisPhoneHas() {
        var m = membership("m1")
        val group = InviteLink(control = m.controlURL, key = "k", owner = "Riley", app = "notes", invite = "g", host = notes, name = "Notes", to = "", group = true)
        assertNull("invited as Sam, not claimed yet", Claim.knownName(group, listOf(m)))
        m = m.copy(guestName = "Sam")
        assertEquals("Sam", Claim.knownName(group, listOf(m)))
        m = m.copy(guestName = "")
        assertNull(Claim.knownName(group, listOf(m)))
        assertNull("a phone new to the owner's network", Claim.knownName(group, emptyList()))
        val named = Claim.request(group, notes, name = "Annie")
        val body = ovenlightJSON.parseToJsonElement(Buffer().also { named.body!!.writeTo(it) }.readUtf8()).jsonObject
        assertEquals("\"Annie\"", body["name"].toString())
    }

    /**
     * A node that joined but holds no app and waits on no other claim can't reach a group's app,
     * so the group link registers it again with its own key, as its join starts.
     */
    @Test
    fun testAGroupLinkRegistersAgainOnlyANodeWithNoAppAndNoOtherClaim() {
        val group = InviteLink(control = URI("https://c.example"), key = "kg", owner = "Riley", app = "notes", invite = "g", host = notes, name = "Notes", to = "", group = true)
        val m = membership("m1").copy(pendingClaims = listOf(PendingClaim(group, Instant.now())))
        assertTrue(Claim.registersAgain("g", m, emptyList()))
        val starter = app(echo, "m1").copy(starterExpires = Instant.now().plusSeconds(3600))
        assertTrue("a starter copy isn't a claimed app", Claim.registersAgain("g", m, listOf(starter)))
        assertFalse("it joins as its person", Claim.registersAgain("g", m, listOf(app(echo, "m1"))))
        assertFalse("not registered yet", Claim.registersAgain("g", m.copy(joined = false), emptyList()))
        val registered = m.copy(pendingClaims = listOf(PendingClaim(group, Instant.now(), registeredNode = true)))
        assertFalse("this link registered it", Claim.registersAgain("g", registered, emptyList()))
        val behind = membership("m1", claiming = listOf(echo)).let { it.copy(pendingClaims = it.pendingClaims + PendingClaim(group, Instant.now())) }
        assertFalse("another claim waits", Claim.registersAgain("g", behind, emptyList()))
        assertFalse(Claim.registersAgain("g", m.copy(pendingClaims = listOf(PendingClaim(group.copy(group = null), Instant.now()))), emptyList()))
    }

    /**
     * A group invite's claim waits for the claims accepted before it, so one waiting for its
     * computer is never dropped: the group's goes once it lands, through the app it adds.
     */
    @Test
    fun testAGroupClaimWaitsForTheClaimsBeforeIt() {
        val head = membership("m1", claiming = listOf(echo)).pendingClaims.single()
        val group = InviteLink(control = URI("https://c.example"), key = "kg", owner = "Riley", app = "notes", invite = "g", host = notes, name = "Notes", to = "", group = true)
        val m = membership("m1").copy(pendingClaims = listOf(head, PendingClaim(group, Instant.now())))
        assertTrue(Claim.waits("g", m, emptyList()))
        assertFalse("the claim before it goes first", Claim.waits("i0", m, emptyList()))
        assertFalse("nothing before it now", Claim.waits("g", m.copy(pendingClaims = m.pendingClaims.drop(1)), emptyList()))
        assertFalse("a person's invite doesn't wait", Claim.waits("g", m.copy(pendingClaims = listOf(head, PendingClaim(group.copy(group = null), Instant.now()))), emptyList()))
        assertFalse(Claim.waits("g", null, emptyList()))
        assertFalse("a claim again for an app already here, which the node holds", Claim.waits("g", m, listOf(app(echo, "m1"))))
        assertTrue("another membership's", Claim.waits("g", m, listOf(app(echo, "m2"))))
    }

    /** whoami says who this phone's person is now, as after a move renames them. */
    @Test
    fun testWhoamiSaysWhoThePhoneIsNow() {
        val wire = File(System.getProperty("ovenlight.wireDir")!!)
        assertEquals("Sam", GuestProbe.user(File(wire, "whoami-guest.json").readBytes()))
        assertNull("the owner's", GuestProbe.user(File(wire, "whoami-owner.json").readBytes()))
        assertNull(GuestProbe.user("""{"role":"guest","user":" "}""".toByteArray()))
    }

    /**
     * A look's whoami gives, host by host, the ID of the person each computer takes this phone
     * for, which a move changes: only a guest's, only an admitted one's, and never an empty one.
     */
    @Test
    fun testWhoamiGivesEachHostsPersonID() = runTest {
        val wire = File(System.getProperty("ovenlight.wireDir")!!)
        val answers = mapOf(
            "coach.tailabc123.ts.net" to FetchResponse(200, File(wire, "whoami-guest.json").readBytes()),
            "recipes.tailabc123.ts.net" to FetchResponse(200, """{"role":"guest","user":"Sam","userId":"guest:p-sam"}""".toByteArray()),
            "own.tailabc123.ts.net" to FetchResponse(200, File(wire, "whoami-owner.json").readBytes()),
            "blank.tailabc123.ts.net" to FetchResponse(200, """{"role":"guest","user":"Sam","userId":""}""".toByteArray()),
            "gone.tailabc123.ts.net" to FetchResponse(403, """{"role":"guest","userId":"guest:p-sam","code":"not_invited"}""".toByteArray()),
        )
        val ids = mutableMapOf<String, String>()
        GuestProbe.probe(answers.keys.toList(), { answers[it.host] }) { host, id, _ -> ids[host] = id }
        assertEquals(mapOf("coach.tailabc123.ts.net" to "guest:7c2e91a4d0", "recipes.tailabc123.ts.net" to "guest:p-sam"), ids)
    }

    @Test
    fun testAClaimSaysWhoThePhoneJoinedAs() {
        val ok = """{"name":"Annie","userId":"guest:7","app":"echo-board","appName":"Echo Board","owner":"Riley"}""".toByteArray()
        assertEquals("Annie", (Claim.interpret(200, body = ok) as Claim.Step.Claimed).response.name)
        assertEquals("It’s with your apps now, shared by Riley. You joined as Annie.", ConnectionCopy.joinedDetail("Riley", "Annie"))
        assertEquals("It’s with your apps now, shared by Riley.", ConnectionCopy.joinedDetail("Riley", null))
    }

    @Test
    fun testAFullGroupSaysSo() {
        val full = """{"error":"this invite was already used by another device","code":"used_elsewhere"}""".toByteArray()
        assertEquals(Claim.Step.Failed(JoinError.GroupFull), Claim.interpret(403, body = full, group = true))
        assertEquals("a person's invite keeps its words", Claim.Step.Failed(JoinError.UsedOnAnotherDevice), Claim.interpret(403, body = full))
        assertEquals("This group link is full or has ended", JoinError.GroupFull.title("Riley", "Notes"))
        assertEquals("Ask Riley for an invite of your own.", JoinError.GroupFull.message("Riley", "Notes"))
        // The connector deletes a group's key at its last place, so registering with it fails.
        for (error in listOf(JoinError.KeyRefused, JoinError.Expired, JoinError.KeyUsed)) {
            assertEquals(JoinError.GroupFull, error.registering(group = true))
            assertEquals("a person's invite keeps its words", error, error.registering(group = false))
        }
        assertEquals(JoinError.Network, JoinError.Network.registering(group = true))
        assertFalse("a full group is final", JoinError.GroupFull.isRetryable)
    }

    @Test
    fun testJoinErrorsFromTheControlServer() {
        assertEquals(JoinError.KeyUsed, JoinError(upMessage = "tsnet.Up: backend: authkey already used"))
        assertEquals(JoinError.Expired, JoinError(upMessage = "tsnet.Up: backend: authkey expired"))
        assertEquals(JoinError.KeyRefused, JoinError(upMessage = "tsnet.Up: backend: invalid key: unable to validate API key"))
        assertEquals(JoinError.Canceled, JoinError(upMessage = "node closed"))
        assertEquals("a node still there, so kept for Try Again", JoinError.Network, JoinError(upMessage = "tsnet.Up: use of closed network connection"))
        assertEquals(JoinError.Network, JoinError(upMessage = "dial tcp: connection refused"))
        assertTrue(JoinError.Network.isRetryable)
        assertFalse(JoinError.KeyUsed.isRetryable)
    }

    /**
     * A guest's phone that Tailnet Lock keeps out joins, and its claim goes unanswered: only the
     * owner signing it lets it in, so the failure says so, and Try again stays.
     */
    @Test
    fun testAJoinOnALockedOutNodeSaysWhoMustSignIt() {
        assertEquals(JoinError.LockedOut, JoinError.Network.onNode(lockedOut = true))
        assertEquals(JoinError.Network, JoinError.Network.onNode(lockedOut = false))
        assertEquals("the connector answered", JoinError.NotInvited, JoinError.NotInvited.onNode(lockedOut = true))
        assertTrue(JoinError.LockedOut.isRetryable)
        assertTrue(JoinError.LockedOut.keepsInvite)
        assertEquals("Riley needs to sign this phone", JoinError.LockedOut.title("Riley", "Echo Board"))
        assertEquals(
            "Riley’s Tailscale network uses Tailnet Lock, which keeps a new phone out until Riley signs it from one of their signing devices. Ask Riley to sign it, then try again.",
            JoinError.LockedOut.message("Riley", "Echo Board"),
        )
        assertEquals("Riley needs to sign this phone", JoinPhase.Failed(JoinError.LockedOut).stopReason("Riley", "Echo Board"))
    }

    @Test
    fun testCancelingStopsOnlyTheNodeRegisteringWithThatInvite() {
        val m = membership("a", claiming = listOf(echo, notes), joined = false)
        assertTrue("the first waiting invite's key registers the node", GuestCleanup.isRegistering(m, with = "i0"))
        assertFalse("a queued invite leaves the node alone", GuestCleanup.isRegistering(m, with = "i1"))
        assertFalse("a joined node keeps the owner's apps", GuestCleanup.isRegistering(membership("a", claiming = listOf(echo)), with = "i0"))
    }

    @Test
    fun testClaimAnswerNamesAreCleanedLikeTheInvites() {
        val invite = InviteLink(
            control = URI("https://c.example"), key = "k", owner = "Riley", app = "echo-board", invite = "i",
            host = echo, name = "Echo Board", to = "Sam",
        )
        val long = "x".repeat(100)
        val names = ClaimResponse(app = " echo\u0007", appName = long, owner = "\nRi\u0000ley ").names(invite)
        assertEquals("Riley", names.owner)
        assertEquals(InviteLink.maxLabel, names.appName.graphemeCount())
        assertEquals("echo", names.app)
        val blank = ClaimResponse(app = null, appName = "  ", owner = "").names(invite)
        assertEquals("the invite's where the answer has none", listOf("Riley", "Echo Board", "echo-board"), listOf(blank.owner, blank.appName, blank.app))
    }

    /** A guest node's status, as the node reports it, with these peers online or not, and the tag each carries. */
    private fun status(backend: String = "Running", peers: Map<String, Boolean>, tags: Map<String, String> = emptyMap()): TailnetStatus {
        val list = peers.entries.joinToString(",") { (host, online) ->
            """"$host":{"DNSName":"$host.","Online":$online,"Tags":[${tags[host]?.let { "\"$it\"" } ?: ""}]}"""
        }
        return TailnetStatus.decode("""{"BackendState":"$backend","Peer":{$list}}""")!!
    }

    @Test
    fun testAnAppNodeGoneFromThePeersIsNoLongerShared() {
        val hosts = setOf(echo, notes)
        assertEquals("offline is still listed", emptySet<String>(), GuestProbe.absentHosts(hosts, status(peers = mapOf(echo to true, notes to false))))
        assertEquals(setOf(notes), GuestProbe.absentHosts(hosts, status(peers = mapOf(echo to true))))
        assertNull("every app gone is a partial list, not a revoke", GuestProbe.absentHosts(hosts, status(peers = emptyMap())))
        assertNull(GuestProbe.absentHosts(hosts, status("Starting", peers = mapOf(echo to true))))

        var absence = PeerAbsence()
        repeat(PeerAbsence.pollsToEnd - 1) { assertEquals(emptySet<String>(), absence.record(setOf(notes))) }
        assertEquals("missing for every poll of a few minutes", setOf(notes), absence.record(setOf(notes)))
        assertEquals("again while still missing, for a host skipped while being claimed", setOf(notes), absence.record(setOf(notes)))

        absence = PeerAbsence()
        repeat(PeerAbsence.pollsToEnd - 1) { absence.record(setOf(notes)) }
        absence.record(emptySet())
        assertEquals("back in the list starts over", emptySet<String>(), absence.record(setOf(notes)))
    }

    /** Echo Board's computer under the name Tailscale gives it after the owner renamed it. */
    private val renamed = "echo-board-1.taildef456.ts.net"

    /** One poll of a guest node holding [apps], as its peers-gone path runs it: the hosts of the apps it takes away. */
    private fun poll(absence: PeerAbsence, apps: List<WebApp>, membership: Membership, status: TailnetStatus): List<String> {
        val hosts = apps.map { Discovery.normalizedHost(it.host) }.toSet()
        val absent = GuestProbe.absentHosts(hosts, status) ?: return emptyList()
        val slugs = apps.mapNotNull { app -> app.slug?.let { Discovery.normalizedHost(app.host) to it } }.toMap()
        val gone = absence.record(absent, slugs, status)
        return GuestCleanup.revokedApps(membership, apps, gone).map { it.host }
    }

    /** The apps the poll count of polls with this status takes away. */
    private fun peersGone(apps: List<WebApp>, membership: Membership, status: TailnetStatus): List<String> {
        val absence = PeerAbsence()
        var gone = emptyList<String>()
        repeat(PeerAbsence.pollsToEnd) { gone = poll(absence, apps, membership, status) }
        return gone
    }

    /**
     * The owner renamed Echo Board's computer in Tailscale: its node keeps its tag under the new
     * name, and the guest's access grant points at the tag, so the app stays.
     */
    @Test
    fun testARenamedAppNodeKeepsItsApp() {
        val apps = listOf(app(echo, "a", "echo-board"), app(notes, "a", "notes"))
        val now = status(
            peers = mapOf(renamed to true, notes to true),
            tags = mapOf(renamed to "tag:ovenlight-app-echo-board", notes to "tag:ovenlight-app-notes"),
        )
        assertEquals("its old name left the peers", setOf(echo), GuestProbe.absentHosts(setOf(echo, notes), now))
        assertEquals(emptyList<String>(), peersGone(apps, membership("a"), now))
    }

    /**
     * Removed from Echo Board while keeping Notes, the guest's device is retagged, which takes Echo
     * Board's node out of its peers under any name: the app goes.
     */
    @Test
    fun testAGuestRemovedFromAnAppDropsIt() {
        val apps = listOf(app(echo, "a", "echo-board"), app(notes, "a", "notes"))
        val retagged = status(peers = mapOf(notes to true), tags = mapOf(notes to "tag:ovenlight-app-notes"))
        assertEquals(listOf(echo), peersGone(apps, membership("a"), retagged))
    }

    /** An unpublished app's node is deleted, so no peer carries its tag. Another app's tag that only begins with it doesn't count. */
    @Test
    fun testAnUnpublishedAppDrops() {
        val apps = listOf(app(echo, "a", "echo-board"), app(notes, "a", "notes"))
        val other = "echo-board-2.taildef456.ts.net"
        val unpublished = status(
            peers = mapOf(notes to true, other to true),
            tags = mapOf(notes to "tag:ovenlight-app-notes", other to "tag:ovenlight-app-echo-board-2"),
        )
        assertEquals(listOf(echo), peersGone(apps, membership("a"), unpublished))
    }

    /**
     * A kept app waits out the poll count like any other: one list that misses its renamed node,
     * as a reshare's new login or a moment's partial list, takes nothing. Its tag gone for good,
     * as after the guest's removal, it goes after the poll count.
     */
    @Test
    fun testAKeptAppSurvivesAPollThatMissesItsNode() {
        val apps = listOf(app(echo, "a", "echo-board"), app(notes, "a", "notes"))
        val kept = status(
            peers = mapOf(renamed to true, notes to true),
            tags = mapOf(renamed to "tag:ovenlight-app-echo-board", notes to "tag:ovenlight-app-notes"),
        )
        val missed = status(peers = mapOf(notes to true), tags = mapOf(notes to "tag:ovenlight-app-notes"))
        val absence = PeerAbsence()
        repeat(PeerAbsence.pollsToEnd + 1) { assertEquals(emptyList<String>(), poll(absence, apps, membership("a"), kept)) }
        assertEquals("one poll without its node", emptyList<String>(), poll(absence, apps, membership("a"), missed))
        repeat(PeerAbsence.pollsToEnd - 2) { assertEquals(emptyList<String>(), poll(absence, apps, membership("a"), missed)) }
        assertEquals("missing for the poll count", listOf(echo), poll(absence, apps, membership("a"), missed))
    }

    /** An app saved with no slug has no tag to look for: its host decides, as before. */
    @Test
    fun testAnAppWithNoSlugGoesByItsHost() {
        val apps = listOf(app(echo, "a"), app(notes, "a", "notes"))
        val now = status(
            peers = mapOf(renamed to true, notes to true),
            tags = mapOf(renamed to "tag:ovenlight-app-echo-board", notes to "tag:ovenlight-app-notes"),
        )
        assertEquals(listOf(echo), peersGone(apps, membership("a"), now))
    }

    /**
     * An invite under a new name reuses the node, whose peers lack its app until the claim
     * retags the device: it's claimed through the owner's other apps first, those listed online
     * first. Anything else claims at the invite's own host, as before.
     */
    @Test
    fun testAClaimGoesThroughAnotherAppOnlyWhenItsHostIsAbsent() {
        val guide = "house-guide.taildef456.ts.net"
        val invite = InviteLink(
            control = URI("https://c.example"), key = "k", owner = "Riley", app = "echo-board", invite = "i", host = echo, name = "Echo", to = "Sam Lee",
        )
        fun through(apps: List<String>, peers: Map<String, Boolean>) = Claim.through(invite, apps, status(peers = peers))
        assertEquals("absent", listOf(guide, notes), through(listOf(notes, guide), mapOf(notes to false, guide to true)))
        assertEquals("an app the peers don't list is skipped", listOf(guide), through(listOf("recipes.taildef456.ts.net", guide), mapOf(guide to true)))
        assertEquals("listed offline", emptyList<String>(), through(listOf(guide), mapOf(echo to false, guide to true)))
        assertEquals("present", emptyList<String>(), through(listOf(guide), mapOf(echo to true, guide to true)))
        assertEquals("no other host", emptyList<String>(), through(listOf("Echo-Board.taildef456.ts.net."), mapOf(guide to true)))
        assertEquals("a list with none of them can't say", emptyList<String>(), through(listOf(guide), mapOf(notes to true)))
        assertEquals(emptyList<String>(), Claim.through(invite, listOf(guide), status("Starting", peers = mapOf(guide to true))))
        assertEquals(emptyList<String>(), Claim.through(invite, listOf(guide), null))
        assertEquals("https://$guide/__ovenlight/claim", Claim.request(invite, guide).url.toString())
    }

    /** A sleeping computer's apps aren't probed, so their tiles say Offline at once rather than after every probe times out. */
    @Test
    fun testAppsOnAComputerListedOfflineArentProbed() {
        val hosts = listOf(echo, "Notes.taildef456.ts.net.", echo)
        fun probed(peers: Map<String, Boolean>, onlineReported: Boolean = true) =
            GuestProbe.hostsToProbe(hosts, status(peers = peers), onlineReported)
        assertEquals(listOf(echo), probed(mapOf(echo to true, notes to false)))
        assertEquals("one not listed yet is probed", listOf(echo, notes), probed(mapOf(echo to true)))
        assertEquals(listOf(echo, notes), GuestProbe.hostsToProbe(hosts, null, onlineReported = true))
        assertEquals(emptyList<String>(), probed(mapOf(echo to false, notes to false)))

        // A network that never said a peer is online may just not tell this node: every app is
        // probed, as in 1.0.1, so ended access is still noticed.
        assertFalse(GuestProbe.reportsOnline(status(peers = mapOf(echo to false, notes to false))))
        assertEquals(listOf(echo, notes), probed(mapOf(echo to false, notes to false), onlineReported = false))
        assertTrue(GuestProbe.reportsOnline(status(peers = mapOf(echo to true, notes to false))))
        assertEquals(
            setOf("Echo-Board.taildef456.ts.net"),
            Discovery.offlineHosts(setOf("Echo-Board.taildef456.ts.net"), status(peers = mapOf(echo to false))),
        )

        val answers = mutableMapOf<String, Boolean>() // what a node records when nothing was left to probe
        assertTrue(NodeManager.isOffline(echo, hasConnector = true, NodeState.Ready, answers, listedOffline = false))
        answers[echo] = true
        assertFalse(NodeManager.isOffline(echo, hasConnector = true, NodeState.Ready, answers, listedOffline = false))
    }

    @Test
    fun testGuestsNeverGetSignInOrOwnerApprovalCopy() {
        val shared = app(echo, "a").copy(sharedBy = "Riley")
        val login = NodeState.NeedsLogin(URI("https://login.example/a"))
        assertNull(NodeActionOverlay.action(login, shared, ownerEnabled = false))
        assertNull(NodeActionOverlay.action(NodeState.Idle, shared, ownerEnabled = false))
        assertNull(NodeActionOverlay.action(NodeState.AwaitingApproval, shared, ownerEnabled = true))
        val own = app("coach.tailabc123.ts.net", null)
        assertEquals(NodeActionOverlay.Action.SignIn, NodeActionOverlay.action(login, own, ownerEnabled = true))
        assertEquals(NodeActionOverlay.Action.SignIn, NodeActionOverlay.action(NodeState.Idle, own, ownerEnabled = false))
        assertEquals(NodeActionOverlay.Action.OwnerApproval, NodeActionOverlay.action(NodeState.AwaitingApproval, own, ownerEnabled = true))
    }

    /**
     * Android only: a sign-in control took before its netmap shows an owner's app as connecting
     * while its wait runs, the placeholder before a page, and as Couldn't connect with Try again
     * past it, over a page or not. With owner mode off no wait ran, so it is the sign-in. A guest's
     * app never shows it.
     */
    @Test
    fun testALandedSignInShowsAnAppConnectingThenCouldntConnect() {
        val landed = NodeState.NeedsLogin(null)
        val own = app("coach.tailabc123.ts.net", null)
        val shared = app(echo, "a").copy(sharedBy = "Riley")
        assertEquals(Cover.Placeholder, Cover.of(null, loaded = false, copyShown = false, AppLoadGate.Waiting, landed, own, ownerEnabled = true, signInPending = true) { "" })
        for (overPage in listOf(false, true)) {
            assertNull("over a page: $overPage", NodeActionOverlay.action(landed, own, ownerEnabled = true, overPage, signInPending = true))
            assertEquals(
                "over a page: $overPage", NodeActionOverlay.Action.Failed(ConnectionCopy.couldNotConnect), NodeActionOverlay.action(landed, own, ownerEnabled = true, overPage),
            )
            assertEquals("over a page: $overPage, owner mode off", NodeActionOverlay.Action.SignIn, NodeActionOverlay.action(landed, own, ownerEnabled = false, overPage))
            assertNull(NodeActionOverlay.action(landed, shared, ownerEnabled = true, overPage, signInPending = true))
            assertNull(NodeActionOverlay.action(landed, shared, ownerEnabled = true, overPage))
        }
    }

    /**
     * With owner mode off and no sign-in, as after Stop using my own computers, one of the owner's
     * apps asks for the sign-in: a name on a tailnet goes through the owner's node, and any other
     * name, refused, takes the owner's node's screen. Only on a tailnet known is it on another account.
     */
    @Test
    fun testAnOwnersAppBeforeTheirSignInAsksForIt() {
        val owner = "owner"
        val onTailnet = app("coach.tailabc123.ts.net", null)
        assertEquals(owner, Routing.node(onTailnet, owner, ownerSuffix = null) { "guest" })
        val elsewhere = app("house-guide.example.internal", null)
        assertNull("refused", Routing.node(elsewhere, owner, ownerSuffix = null) { "guest" })
        assertEquals(owner, NodeActionOverlay.coverNode(null, owner, elsewhere, refused = true, ownerSuffix = null))
        assertEquals(NodeActionOverlay.Action.SignIn, NodeActionOverlay.action(NodeState.Idle, elsewhere, ownerEnabled = false))
        assertNull("on another account", NodeActionOverlay.coverNode(null, owner, elsewhere, refused = true, ownerSuffix = "tailabc123.ts.net"))
        assertNull("a guest's", NodeActionOverlay.coverNode(null, owner, app("echo.tailabc123.ts.net", "a").copy(sharedBy = "Riley"), refused = true, ownerSuffix = null))
        assertEquals("its own", "guest", NodeActionOverlay.coverNode("guest", owner, onTailnet, refused = false, ownerSuffix = null))
    }

    /** Over a copy, sign-in, approval and a stuck node still show; another failure doesn't, since the copy says the computer is away and its Try again restarts the node. */
    @Test
    fun testSignInAndApprovalShowOverACopy() {
        val own = app("coach.tailabc123.ts.net", null)
        val login = NodeState.NeedsLogin(URI("https://login.example/a"))
        assertEquals(NodeActionOverlay.Action.SignIn, NodeActionOverlay.action(login, own, ownerEnabled = true, overPage = true))
        assertEquals(NodeActionOverlay.Action.OwnerApproval, NodeActionOverlay.action(NodeState.AwaitingApproval, own, ownerEnabled = true, overPage = true))
        assertNull(NodeActionOverlay.action(NodeState.Failed(ConnectionCopy.stopped), own, ownerEnabled = true, overPage = true))
        assertEquals(
            "a stuck node, which no Try again restarts", NodeActionOverlay.Action.Failed(ConnectionCopy.stuck),
            NodeActionOverlay.action(NodeState.Failed(ConnectionCopy.stuck), own, ownerEnabled = true, overPage = true),
        )
        assertEquals(NodeActionOverlay.Action.Failed(ConnectionCopy.stopped), NodeActionOverlay.action(NodeState.Failed(ConnectionCopy.stopped), own, ownerEnabled = true))
    }

    /** A live page that loaded gets the node's screen for sign-in, approval and a stuck node, as its copy does, since its calls' look ends at them. Another failure stays quiet, for the page's own Can't reach, and a load error says its own. */
    @Test
    fun testTheNodesScreenCoversALoadedLivePage() {
        val own = app("coach.tailabc123.ts.net", null)
        val login = NodeState.NeedsLogin(URI("https://login.example/a"))
        fun cover(state: NodeState, error: String? = null, loaded: Boolean = true) =
            Cover.of(error, loaded, copyShown = false, AppLoadGate.Ready, state, own, ownerEnabled = true) { "" }
        assertEquals("a live page whose node needs sign-in says nothing", Cover.Node(NodeActionOverlay.Action.SignIn), cover(login))
        assertEquals(Cover.Node(NodeActionOverlay.Action.OwnerApproval), cover(NodeState.AwaitingApproval))
        assertEquals(Cover.Node(NodeActionOverlay.Action.Failed(ConnectionCopy.stuck)), cover(NodeState.Failed(ConnectionCopy.stuck)))
        assertEquals(Cover.None, cover(NodeState.Failed("x")))
        assertEquals(Cover.None, cover(NodeState.Ready))
        assertEquals(Cover.Error("x"), cover(login, error = "x"))
        assertEquals(Cover.Node(NodeActionOverlay.Action.Failed("x")), cover(NodeState.Failed("x"), loaded = false))
    }

    /**
     * The page is out of reach, for TalkBack too, under each cover: the node's screen over a page
     * that loaded, a load error over one, and the placeholder before one loads. Only a page that
     * loaded with neither is in reach.
     */
    @Test
    fun testEachCoverTakesThePageOutOfReach() {
        val own = app("coach.tailabc123.ts.net", null)
        val login = NodeState.NeedsLogin(URI("https://login.example/a"))
        fun covers(state: NodeState, error: String? = null, loaded: Boolean = true) =
            Cover.of(error, loaded, copyShown = false, AppLoadGate.Ready, state, own, ownerEnabled = true) { "" }.covers
        assertTrue("the node's screen", covers(login))
        assertTrue("a load error", covers(NodeState.Ready, error = "x"))
        assertTrue("the placeholder", covers(NodeState.Ready, loaded = false))
        assertFalse(covers(NodeState.Ready))
    }

    /**
     * Can't reach, when the phone's own connection never came up, is Couldn't connect, which
     * asks to check the phone, owner's app or guest's: no computer was asked.
     */
    @Test
    fun testAPhoneThatNeverConnectedSeesCouldntConnect() {
        val own = app("coach.tailabc123.ts.net", null)
        fun cover(neverConnected: Boolean) = Cover.of(null, loaded = false, copyShown = false, AppLoadGate.Unreachable, NodeState.Connecting, own, ownerEnabled = true, neverConnected = neverConnected) { "asleep" }
        assertEquals(Cover.CouldNotConnect, cover(neverConnected = true))
        assertEquals(Cover.CantReach("asleep"), cover(neverConnected = false))
        assertTrue(cover(neverConnected = true).covers)
        assertEquals("Couldn’t connect", ConnectionCopy.couldNotConnect)
        assertEquals("Check that your phone is online, then try again.", ConnectionCopy.couldNotConnectDetail)
        CopyRules.assertNeutral(ConnectionCopy.couldNotConnectDetail)
    }

    /**
     * A starter past its expiry that can't reach its computer, with no copy to open, says the
     * invite no longer works, in joining's words, and not that the computer may be asleep. One
     * still within its expiry says Can't reach.
     */
    @Test
    fun testAnExpiredStarterSaysItsInviteNoLongerWorks() {
        val starter = app("coach.other.ts.net", "m1").copy(name = "Coach", sharedBy = "Sam", starterExpires = Instant.now().plusSeconds(3600))
        fun cover(app: WebApp) = Cover.of(null, loaded = false, copyShown = false, AppLoadGate.Unreachable, null, app, ownerEnabled = true) { "asleep" }
        assertEquals(Cover.CantReach("asleep"), cover(starter))
        assertEquals(
            Cover.CantReach("Invites expire, and each works only once. Ask Sam for a new one.", "This invite no longer works", inviteEnded = true),
            cover(starter.copy(starterExpires = Instant.now().minusSeconds(1))),
        )
    }

    /** Back goes back in the page only while nothing covers it: under the node's screen, Can't reach or a load error, it closes the app, as the cover's Back to Apps does, and leaves the page as the cover keeps it. */
    @Test
    fun testBackUnderACoverLeavesTheApp() {
        val own = app("coach.tailabc123.ts.net", null)
        val login = NodeState.NeedsLogin(URI("https://login.example/a"))
        fun inPage(state: NodeState, error: String? = null, loaded: Boolean = true, copyShown: Boolean = false, gate: AppLoadGate = AppLoadGate.Ready) =
            Cover.of(error, loaded, copyShown, gate, state, own, ownerEnabled = true) { "" }.backInPage { true }
        assertFalse("sign-in over a loaded page", inPage(login))
        assertFalse("approval over a loaded page", inPage(NodeState.AwaitingApproval))
        assertFalse("a stuck node over a loaded page", inPage(NodeState.Failed(ConnectionCopy.stuck)))
        assertFalse("sign-in over a copy", inPage(login, loaded = false, copyShown = true))
        assertFalse("Can't reach after a lost load", inPage(NodeState.Ready, loaded = false, gate = AppLoadGate.Unreachable))
        assertFalse("a load error", inPage(NodeState.Ready, error = "x"))
        assertTrue("the page, with somewhere to go back to", inPage(NodeState.Ready))
        assertFalse("the page, with nowhere to go back to", Cover.None.backInPage { false })
    }
}
