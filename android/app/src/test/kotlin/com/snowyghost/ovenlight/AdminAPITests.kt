package com.snowyghost.ovenlight

import java.io.File
import java.net.URI
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class AdminAPITests {
    @get:Rule
    val temp = TemporaryFolder()

    /**
     * The connector's own examples of everything Ovenlight reads (connector/wire.go writes
     * them): each must decode in full, and a new one needs a line here.
     */
    @Test
    fun testDecodesEveryGoldenFileFromTheConnector() {
        val wire = File(System.getProperty("ovenlight.wireDir")!!)
        val files = wire.listFiles { file -> file.extension == "json" }.orEmpty().sortedBy { it.name }
        assertFalse(files.isEmpty())
        fun json(data: ByteArray): JsonElement = Json.parseToJsonElement(data.decodeToString())
        fun count(data: ByteArray, key: String? = null): Int {
            val list = if (key == null) json(data) else json(data).jsonObject[key]
            return (list as? JsonArray)?.size ?: 0
        }
        fun string(data: ByteArray, key: String): String? = ((json(data) as? JsonObject)?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
        for (file in files) {
            val name = file.nameWithoutExtension
            val data = file.readBytes()
            when {
                name == "apps" -> {
                    val apps = AdminAPI.decodeEach(AdminApp.decoder, data).elements
                    assertEquals(count(data), apps.size)
                    assertEquals(listOf("coach.tail1.ts.net", null), apps.map { it.host })
                    assertEquals(listOf("owner", "owner"), apps.map { it.keepWarm })
                    assertEquals(listOf("ncoach", null), apps.map { it.node })
                }
                name == "guests" -> {
                    val list = AdminAPI.decode(AdminGuestList.decoder, data)
                    assertEquals(count(data, "guests"), list.guests.size)
                    assertEquals(count(data, "invites"), list.invites.size)
                    assertEquals(count(data, "groupInvites"), list.groupInvites.size)
                    assertTrue(list.offersGroupInvites && list.offersMove)
                    assertEquals(listOf(false, true), list.groupInvites.map { it.canceledWhy != null })
                    assertEquals("Annie joined through the open link", listOf("Family chat"), list.openGroups(list.guests).map { it.to })
                    assertEquals(listOf(true, false, false, false, false), list.guests.map { it.lastOpened != null })
                    assertEquals("App Review joined through a review invite", listOf(false, false, false, false, true), list.guests.map { it.review })
                    assertNotNull(list.openedSince)
                    assertEquals(AdminTaggedDevices(apps = 1, guests = 3, tailnet = 5), list.taggedDevices)
                }
                name == "invite-created-group" -> {
                    val result = AdminAPI.decode(AdminShareResult.decoder, data)
                    assertTrue(result.invite.group)
                    assertEquals("a group invite is no one's", "", result.invite.person)
                    assertTrue(result.invite.places > 0)
                    val link = InviteLink.parse(URI(result.link!!), allowLocalHTTP = false)
                    assertTrue(link.isGroup)
                    assertEquals(result.invite.id, link.invite)
                    assertEquals(link, InviteLink.parse(URI(string(data, "appLink")!!), allowLocalHTTP = false))
                }
                name == "guest-moved" || name == "guest-moved-with-errors" -> {
                    val result = AdminAPI.decode(AdminMoveResult.decoder, data)
                    assertEquals(count(data, "errors"), result.errors?.size ?: 0)
                    if (name == "guest-moved-with-errors") {
                        assertTrue("the retag that failed", result.errors!!.single().startsWith("Moved, but tagging device nSamPad"))
                    } else {
                        assertNull(result.errors)
                    }
                }
                name == "invite-canceled" -> AdminAPI.decode(AdminInvite.decoder, data)
                name == "invite-created" -> {
                    val result = AdminAPI.decode(AdminShareResult.decoder, data)
                    val sent = result.sentMessage!!
                    assertEquals(sent, result.message)
                    val link = result.link!!
                    assertTrue(sent.endsWith(link))
                    assertEquals("without the connector's message, just the link", link, result.copy(sentMessage = null).message)

                    // The links the connector writes read back as the invite it made.
                    val invite = InviteLink.parse(URI(link), allowLocalHTTP = false)
                    val appLink = InviteLink.parse(URI(string(data, "appLink")!!), allowLocalHTTP = false)
                    assertEquals("the universal link and the app link carry the same invite", invite, appLink)
                    assertEquals(result.invite.id, invite.invite)
                    assertEquals(result.invite.app, invite.app)
                    assertEquals(result.invite.to, invite.to)
                    assertEquals("coach.tail1.ts.net", invite.host)
                    assertEquals("https://controlplane.tailscale.com", invite.control.toString())
                    assertEquals("tskey-auth-kExample1CNTRL-ExampleSecretNotReal", invite.key)
                }
                name == "guest-removed" || name == "guest-removed-with-errors" -> {
                    val result = AdminAPI.decode(AdminRevokeResult.decoder, data)
                    assertEquals(count(data, "removed"), result.removed.size)
                    if (name == "guest-removed-with-errors") {
                        assertEquals(
                            listOf(
                                "Blocked on your computer, but deleting device nSamPhone from the tailnet failed (retried every few minutes): " +
                                    "tailscale api: DELETE /api/v2/device/nSamPhone: 500 Internal Server Error",
                            ),
                            result.errors,
                        )
                    }
                }
                name == "feedback" ->
                    assertEquals(listOf(true, false), AdminAPI.decodeEach(AdminFeedback.decoder, data).elements.map { it.hasScreenshot })
                name == "claim" -> assertTrue(name, Claim.interpret(200, body = data) is Claim.Step.Claimed)
                name == "copy" -> {
                    val manifest = CopyManifest.decode(data) ?: throw AssertionError("copy: no manifest")
                    assertEquals(listOf("/", "/app.js"), manifest.entries.map { it.path })
                    assertEquals("owner", (json(data).jsonObject["whoami"]!!.jsonObject["role"] as JsonPrimitive).content)
                }
                // Pilot Light's state: its shape stays put, and the sleep alert's settings decode.
                name == "pilot-light" -> {
                    val state = json(data).jsonObject
                    assertEquals(
                        listOf(
                            "active", "alerts", "alertsDefault", "apps", "computer", "devices", "expires", "proof", "quiet",
                            "refused", "sleepPhoneLimit", "utcOffset",
                        ),
                        state.keys.sorted(),
                    )
                    assertNotNull(string(data, "expires"))
                    val status = PilotLightStatus.decode(data)
                    assertTrue(status.refused)
                    assertEquals(SleepAlert(true, byDefault = true, quiet = QuietHours.decode(state["quiet"]), utcOffset = -420), status.sleepAlert)
                    assertNotNull(status.sleepAlert?.quiet)
                    assertEquals("Studio Mac", status.computer)
                    val apps = state["apps"] as JsonArray
                    assertEquals(listOf("coach", "chores"), apps.map { (it.jsonObject["slug"] as JsonPrimitive).content })
                    assertEquals("the chores app's copy is too large", listOf(false, true), status.apps.map { it.tooLarge })
                    assertEquals(
                        listOf("copiesOff", "missing", "old", "phoneLimit", "refused", "slug", "waits"),
                        apps[0].jsonObject.keys.sorted(),
                    )
                }
                name == "whoami-guest" || name == "whoami-owner" -> assertEquals(Reach.Reached, GuestProbe.classify(200, body = data))
                // The phone reads only the status; the answer stays an object with the item's ID.
                name == "feedback-sent" -> assertNotNull(string(data, "id"))
                name == "site-manifest" -> {
                    val manifest = OvenlightManifest.parse(data)!!
                    assertEquals(string(data, "name"), manifest.name)
                    assertEquals(string(data, "slug"), manifest.slug)
                    assertEquals(string(data, "icon"), manifest.icon)
                    assertEquals(string(data, "themeColor"), manifest.themeColor)
                    assertNotNull("the icon is on the app's own host", DiscoveredApp("coach.tail1.ts.net", manifest).iconURL)
                    val target = manifest.shareTarget!!
                    assertEquals("link", target.params.url)
                    assertTrue(target.canSend(WebApp("Coach", URI("https://coach.tail1.ts.net/"))))
                }
                name == "error-name_taken" -> {
                    assertEquals(Claim.Step.NameTaken, Claim.interpret(409, body = data, group = true))
                    assertEquals("name_taken", ConnectorError(null, data)?.code)
                    assertNotNull(AdminAPI.errorMessage(data))
                }
                // The refusal for someone who named themselves on a group link: a code this version
                // doesn't know yet, so it's an unknown failure, and the invite and move screens show
                // the connector's own sentence.
                name == "error-self_named" -> {
                    assertNull(ConnectorError(null, data))
                    val sentence = string(data, "error")
                    assertNotNull(sentence)
                    assertEquals(sentence, AdminAPI.errorMessage(data))
                }
                name.startsWith("error-") -> {
                    assertEquals(name.removePrefix("error-"), ConnectorError(null, data)?.code)
                    assertNotNull(AdminAPI.errorMessage(data))
                }
                else -> fail("$name.json: decode it here")
            }
        }
    }

    @Test
    fun testOffersGroupInvitesAndMovingOnlyWhereTheConnectorCan() {
        fun list(json: String) = AdminAPI.decode(AdminGuestList.decoder, json.toByteArray())
        val both = list("""{"guests":[],"invites":[],"can":["group","move"]}""")
        assertTrue(both.offersGroupInvites && both.offersMove)
        val move = list("""{"guests":[],"can":["move","later"]}""")
        assertFalse(move.offersGroupInvites)
        assertTrue(move.offersMove)
        val older = list("""{"guests":[],"invites":[]}""")
        assertFalse("an older connector gets neither", older.offersGroupInvites || older.offersMove)
        val guest = AdminGuest("d1", "p1", "", "coach", Instant.parse("2026-10-01T12:00:00Z"), inviteId = "i2")
        assertTrue(move.canMove(listOf(guest)))
        assertFalse("an older connector can't move anyone", older.canMove(listOf(guest)))
    }

    /** The connector refuses to move a device that joined through a review invite, whose invite no longer lists once claimed. */
    @Test
    fun testAMoveIsNotOfferedForAGuestWhoseInviteIsUnderReview() {
        val list = AdminAPI.decode(
            AdminGuestList.decoder,
            ("""{"guests":[{"deviceId":"d1","person":"p1","name":"App Review","app":"coach","claimedAt":"2026-10-01T12:00:00Z","inviteId":"r1","review":true},""" +
                """{"deviceId":"d2","person":"p1","name":"App Review","app":"coach","claimedAt":"2026-10-01T12:00:00Z","inviteId":"i2"}],"invites":[],"can":["move"]}""").toByteArray(),
        )
        assertFalse(list.canMove(list.guests.take(1)))
        assertTrue(list.canMove(list.guests.drop(1)))
        assertFalse("one reviewed device holds the person back", list.canMove(list.guests))
    }

    /** Group links list apart from people's invites, open ones and those the connector canceled. */
    @Test
    fun testDecodesAGroupInvite() {
        val group = """{"id":"g1","to":"Family chat","person":"","app":"coach","state":"sent","expires":"2026-10-04T12:00:00Z","group":true,"joined":3,"places":10}"""
        val canceled = """{"id":"g2","to":"Book club","person":"","app":"coach","state":"canceled","expires":"2026-10-04T12:00:00Z","group":true,"joined":4,"places":10,"canceledWhy":"the link may have reached people outside the group"}"""
        val json = """{"guests":[],"invites":[{"id":"i1","to":"Kim","person":"pKim","app":"coach","state":"sent","expires":"2026-10-08T12:00:00Z"}],"groupInvites":[$group,$canceled]}"""
        val list = AdminAPI.decode(AdminGuestList.decoder, json.toByteArray())
        assertEquals(listOf("Kim"), list.invites.map { it.to })
        assertFalse(list.invites[0].group)
        assertEquals(listOf("g1", "g2"), list.groupInvites.map { it.id })
        val open = list.groupInvites[0]
        assertEquals(listOf(1L, 3L, 10L), listOf(if (open.group) 1L else 0L, open.joined, open.places))
        assertEquals("", open.person)
        assertNull(open.canceledWhy)
        assertEquals("the link may have reached people outside the group", list.groupInvites[1].canceledWhy)
    }

    @Test
    fun testDecodesTheMoveAnswer() {
        val json = """{"from":"Eugene","to":"Annie","person":"p2","guests":[{"deviceId":"nAnnie","person":"p2","name":"Annie","app":"coach","claimedAt":"2026-10-01T12:00:00Z"}]}"""
        assertNull(AdminAPI.decode(AdminMoveResult.decoder, json.toByteArray()).errors)
        val saving = """{"errors":["moved, but saving that failed; run `ovenlight doctor`"]}"""
        assertEquals(
            "shown as a removal's are", listOf("Moved, but saving that failed; run ovenlight doctor"),
            AdminAPI.decode(AdminMoveResult.decoder, saving.toByteArray()).errors,
        )
    }

    @Test
    fun testAMoveNamesSomeoneNewOrAPersonByID() {
        fun body(target: AdminMoveTarget): Map<String, String> {
            val request = AdminAPI.request("coach.tail1.ts.net", "POST", AdminAPI.path("/v1/guests/", "nAnnie") + "/move", target.body)!!
            assertEquals("/v1/guests/nAnnie/move", request.url.encodedPath)
            return ovenlightJSON.decodeFromString(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
        }
        assertEquals(mapOf("to" to "Annie"), body(AdminMoveTarget.New("Annie")))
        assertEquals(mapOf("person" to "p2"), body(AdminMoveTarget.Person("p2")))
    }

    @Test
    fun testOneUnreadableRecordDoesntCostTheRest() {
        val apps = """[{"slug":"coach","name":"Coach"},{"name":"No slug"},{"slug":"notes","name":"Notes","guests":"many","newField":{}}]"""
        val each = AdminAPI.decodeEach(AdminApp.decoder, apps.toByteArray())
        assertEquals(listOf(1), each.skipped)
        val decoded = each.elements
        assertEquals(listOf("coach", "notes"), decoded.map { it.slug })
        assertEquals("what isn't essential falls back", listOf(0L, 0L), decoded.map { it.guests })
        assertEquals("counts are 64 bits, as iOS's Int", 3_000_000_000L, AdminAPI.decodeEach(AdminApp.decoder, """[{"slug":"a","name":"A","guests":3000000000}]""".toByteArray()).elements.single().guests)

        val guests = """{"guests":[{"deviceId":"7","person":"p1","app":"echo","claimedAt":"2026-09-28T17:05:00Z"},{"deviceId":"8"}],"invites":null}"""
        val list = AdminAPI.decode(AdminGuestList.decoder, guests.toByteArray())
        assertEquals(listOf("7"), list.guests.map { it.deviceId })
        assertEquals(emptyList<AdminInvite>(), list.invites)
    }

    /**
     * Each listed app's tile stands on its address, or with none, on one its slug names, so a
     * listing keeps an address only when it's a URL with a host, and no app whose slug can't
     * name one.
     */
    @Test
    fun testAListedAppsTileAlwaysHasAnAddress() {
        val apps = """[{"slug":"a b","name":"Spaced"},{"slug":"echo\n","name":"Echo"},{"slug":"coach","name":"Coach","url":""},{"slug":"notes","name":"Notes","url":"https://["},""" +
            """{"slug":"book","name":"Book","url":"/book"},{"slug":"chores","name":"Chores","url":"https://chores.t.ts.net/"}]"""
        val decoded = AdminAPI.decodeEach(AdminApp.decoder, apps.toByteArray()).elements
        assertEquals(listOf("coach", "notes", "book", "chores"), decoded.map { it.slug })
        assertEquals(listOf(null, null, null, "https://chores.t.ts.net/"), decoded.map { it.url })
    }

    @Test
    fun testRequestsCarryTheHeaderOnlyForChanges() {
        val get = AdminAPI.request(host = "echo.e2e.ovenlight.test", method = "GET", path = "/v1/apps")!!
        assertEquals("https://echo.e2e.ovenlight.test:8443/v1/apps", get.url.toString())
        assertNull(get.header(AdminAPI.header))
        val post = AdminAPI.request(host = "echo.e2e.ovenlight.test", method = "POST", path = "/v1/invites", body = mapOf("to" to "Sam", "app" to "echo"))!!
        assertEquals("1", post.header("X-Ovenlight-Request"))
        val sent = Buffer().also { post.body!!.writeTo(it) }.readUtf8()
        val body = ovenlightJSON.decodeFromString(MapSerializer(String.serializer(), String.serializer()), sent)
        assertEquals(mapOf("to" to "Sam", "app" to "echo"), body)
        val delete = AdminAPI.request(host = "h.test", method = "DELETE", path = AdminAPI.path("/v1/guests/", "Sam Lee/x"))!!
        assertEquals("/v1/guests/Sam%20Lee%2Fx", delete.url.encodedPath)
        assertEquals("1", delete.header(AdminAPI.header))
        assertEquals("the admin API is for the owner only", AdminAPI.errorMessage("""{"error":"the admin API is for the owner only"}""".toByteArray()))
    }

    /**
     * An owner's host that doesn't answer brings another look when it's a shareable app's node, a
     * private app's untagged node already found, or new this look; a laptop or TV without a
     * connector misses once, and then no more.
     */
    @Test
    fun testWatchesAppHostsAndNewOnes() {
        val json = """
        {"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"tailabc123.ts.net"},
         "Self":{"DNSName":"phone.tailabc123.ts.net.","OS":"android","UserID":1},
         "Peer":{"a":{"DNSName":"Coach.tailabc123.ts.net.","OS":"linux","Online":true,"Tags":["tag:ovenlight-app-coach"]},
                 "b":{"DNSName":"notes.tailabc123.ts.net.","OS":"linux","Online":true,"UserID":1},
                 "c":{"DNSName":"tv.tailabc123.ts.net.","OS":"tvOS","Online":true,"UserID":1}}}
        """
        val status = TailnetStatus.decode(json)
        val (coach, notes, tv) = listOf("coach.tailabc123.ts.net", "notes.tailabc123.ts.net", "tv.tailabc123.ts.net")
        val hosts = listOf(coach, notes, tv)
        assertEquals("all new", setOf(coach, notes, tv), Discovery.watchedHosts(hosts, status, found = emptySet(), apps = emptyList(), seenBefore = emptySet()))
        assertEquals(
            "the private app found on the untagged node, not the TV",
            setOf(coach, notes), Discovery.watchedHosts(hosts, status, found = setOf(notes), apps = emptyList(), seenBefore = hosts.toSet()),
        )
        assertEquals(setOf(coach), Discovery.watchedHosts(hosts, status, found = emptySet(), apps = emptyList(), seenBefore = hosts.toSet()))
    }

    /**
     * A private app that misses a look leaves the node's list, but its tile stays on the
     * launcher, so its host stays watched and the next miss brings another look. An app added
     * by its address isn't watched for this, nor one someone shared.
     */
    @Test
    fun testAPrivateAppOnTheLauncherStaysWatchedAfterAMiss() {
        val json = """
        {"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"tailabc123.ts.net"},
         "Self":{"DNSName":"phone.tailabc123.ts.net.","OS":"android","UserID":1},
         "Peer":{"b":{"DNSName":"notes.tailabc123.ts.net.","OS":"linux","Online":true,"UserID":1},
                 "c":{"DNSName":"tv.tailabc123.ts.net.","OS":"linux","Online":true,"UserID":1},
                 "d":{"DNSName":"book.tailabc123.ts.net.","OS":"linux","Online":true,"UserID":1}}}
        """
        val status = TailnetStatus.decode(json)
        val hosts = listOf("notes.tailabc123.ts.net", "tv.tailabc123.ts.net", "book.tailabc123.ts.net")
        val notes = WebApp(name = "Notes", startURL = URI("https://Notes.tailabc123.ts.net/"), discovered = true)
        val typed = WebApp(name = "TV", startURL = URI("https://tv.tailabc123.ts.net/"))
        val shared = WebApp(name = "Book Club", startURL = URI("https://book.tailabc123.ts.net/"), discovered = true, membershipID = "riley")
        assertEquals(setOf("notes.tailabc123.ts.net"), Discovery.watchedHosts(hosts, status, found = emptySet(), apps = listOf(notes, typed, shared), seenBefore = hosts.toSet()))
    }

    @Test
    fun testAsksOnlyOnlineMachines() {
        val json = """
        {"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"tailabc123.ts.net"},
         "Self":{"DNSName":"phone.tailabc123.ts.net.","OS":"iOS","UserID":1},
         "Peer":{"a":{"DNSName":"coach.tailabc123.ts.net.","OS":"linux","Online":true,"Tags":["tag:ovenlight-app-coach"]},
                 "b":{"DNSName":"notes.tailabc123.ts.net.","OS":"linux","Online":false,"Tags":["tag:ovenlight-app-notes"]}}}
        """
        val status = TailnetStatus.decode(json)!!
        val apps = listOf("coach", "notes").map { WebApp(name = it, startURL = URI("https://$it.tailabc123.ts.net/"), discovered = true) }
        assertEquals(
            "an offline computer can only time out",
            listOf("coach.tailabc123.ts.net"),
            OwnerSharing.candidateHosts(apps, discovered = emptyList(), ownersHosts = Discovery.candidateHosts(status).toSet()),
        )
    }

    @Test
    fun testFirstRoundAsksEachKnownMachineOnce() {
        fun app(slug: String) = AdminApp(slug = slug, name = slug, url = "https://$slug.t.ts.net/", online = true, shareable = true, guests = 0)
        val candidates = listOf("coach", "echo", "notes", "web").map { "$it.t.ts.net" }
        assertEquals("nothing known: every host", candidates, OwnerSharing.firstRound(candidates, known = emptyList()))
        val known = listOf(
            OwnerSharing.Machine(adminHost = "notes.t.ts.net", apps = listOf(app("coach"), app("notes"))),
            OwnerSharing.Machine(adminHost = "gone.t.ts.net", apps = listOf(app("echo"))),
        )
        assertEquals(
            "the host a computer answered on first, and hosts no computer still online listed",
            listOf("notes.t.ts.net", "echo.t.ts.net", "web.t.ts.net"),
            OwnerSharing.firstRound(candidates, known),
        )
    }

    private val k1 = "aaaa-1111-aaaa-1111-aaaa"
    private val k2 = "bbbb-2222-bbbb-2222-bbbb"
    private val k3 = "cccc-3333-cccc-3333-cccc"
    private val k9 = "9999-9999-9999-9999-9999"

    private fun listedApp(slug: String, node: String? = null, url: Boolean = true, host: String = slug) =
        AdminApp(slug = slug, name = slug, url = if (url) "https://$host.t.ts.net/" else null, online = true, node = node)

    private fun kept(slug: String, node: String? = null, host: String? = slug) = OwnerSharing.LastListing.ListedApp(slug, host?.let { "$it.t.ts.net" }, node)

    private fun stated(code: String?, vararg apps: AdminApp, skipped: List<Int> = emptyList()) = OwnerSharing.Answer(code, EachDecoded(apps.toList(), skipped))

    /** The owner's map: each app node by slug, its stable ID and whether it's online. */
    private fun map(vararg nodes: Triple<String, String, Boolean>, loaded: Boolean = true) = TailnetStatus.decode(
        status(
            "Running",
            self = """"Self":{"HostName":"phone","DNSName":"phone.t.ts.net.","OS":"android","Online":$loaded,"UserID":1},""",
            peers = nodes.joinToString(",") { (slug, id, online) -> """"$slug":{"HostName":"$slug","DNSName":"$slug.t.ts.net.","OS":"linux","Online":$online,"ID":"$id"}""" },
            suffix = "t.ts.net",
        ),
    )

    private fun at(slug: String, id: String, online: Boolean = true) = Triple(slug, id, online)

    /**
     * The removals table (fixes/STATUS.md), one row each: the Mac states K1 and last listed Chores
     * (c1) and Notes (n1), the PC K2 and Coach (k1). The map is the owner's status read after the
     * answers. Only a found app goes, never one added by hand or shared at the same address.
     */
    @Test
    fun testAnAppItsComputerNoLongerListsWasUnpublished() {
        fun phone(slug: String) = WebApp(name = slug, startURL = URI("https://$slug.t.ts.net/"), discovered = true)
        val notes = phone("notes")
        val phoneApps = listOf(
            phone("chores"), notes, phone("coach"), phone("blog"),
            WebApp(name = "by hand", startURL = URI("https://notes.t.ts.net/")),
            WebApp(name = "shared", startURL = URI("https://notes.t.ts.net/"), discovered = true, membershipID = "m1"),
        )
        val owners = listOf("chores", "notes", "coach", "blog", "family-notes").map { "$it.t.ts.net" }.toSet()
        val mac = OwnerSharing.LastListing(listOf(kept("chores", "c1"), kept("notes", "n1")))
        val pc = OwnerSharing.LastListing(listOf(kept("coach", "k1")))
        val before = mapOf(k1 to mac, k2 to pc)
        val chores = "chores.t.ts.net" to stated(k1, listedApp("chores", "c1"))
        data class Row(
            val name: String, val answers: Map<String, OwnerSharing.Answer>, val map: TailnetStatus?, val gone: List<WebApp>,
            val after: Map<String, OwnerSharing.LastListing>, val before: Map<String, OwnerSharing.LastListing> = mapOf(k1 to mac, k2 to pc),
            val vouching: Set<String> = owners,
        )
        val choresOnly = OwnerSharing.LastListing(listOf(kept("chores", "c1")))
        val rows = listOf(
            Row("dropped from its computer's list, its node still there", mapOf(chores), map(at("chores", "c1"), at("notes", "n1", online = false)), listOf(notes), before + (k1 to choresOnly)),
            Row("dropped, its node deleted (a shareable app)", mapOf(chores), map(at("chores", "c1")), emptyList(), before + (k1 to choresOnly)),
            Row("moved to a computer that didn't answer (A5-2)", mapOf(chores), map(at("notes", "n2")), emptyList(), before + (k1 to choresOnly)),
            Row(
                "moved to a computer new to the phone, the old one silent (S7-1)", mapOf("notes.t.ts.net" to stated(k3, listedApp("notes", "n2"), listedApp("blog", "b3"))),
                map(at("notes", "n2"), at("blog", "b3"), at("chores", "c1")), emptyList(), before + (k3 to OwnerSharing.LastListing(listOf(kept("notes", "n2"), kept("blog", "b3")))),
            ),
            Row("the map hasn't loaded", mapOf(chores), map(at("chores", "c1"), at("notes", "n1"), loaded = false), emptyList(), before + (k1 to OwnerSharing.LastListing(listOf(kept("chores", "c1"), kept("notes", "n1"))))),
            Row(
                "a listing kept before computer codes", mapOf(chores), map(at("notes", "n1")), emptyList(), mapOf(k1 to choresOnly),
                before = OwnerSharing.listings("""[{"adminHost":"chores.t.ts.net","apps":[{"slug":"chores","host":"chores.t.ts.net"},{"slug":"notes","host":"notes.t.ts.net"}]}]"""),
            ),
            Row(
                "the same slug at a new address (S7-2)", mapOf("chores.t.ts.net" to stated(k1, listedApp("chores", "c1"), listedApp("notes", "n1", host = "family-notes"))),
                map(at("family-notes", "n1")), emptyList(), before + (k1 to OwnerSharing.LastListing(listOf(kept("chores", "c1"), kept("notes", "n1", host = "family-notes")))),
            ),
            Row(
                "an unread entry on another computer (S7-2)", mapOf(chores, "coach.t.ts.net" to stated(k2, listedApp("coach", "k1"), skipped = listOf(1))),
                map(at("notes", "n1")), emptyList(), before,
            ),
            Row(
                "moved, both answer", mapOf(chores, "coach.t.ts.net" to stated(k2, listedApp("coach", "k1"), listedApp("notes", "n2"))),
                map(at("notes", "n2")), emptyList(), mapOf(k1 to choresOnly, k2 to OwnerSharing.LastListing(listOf(kept("coach", "k1"), kept("notes", "n2")))),
            ),
            Row(
                "a first answer, still starting, every app listed", mapOf("chores.t.ts.net" to stated(k1, listedApp("chores", "c1"), listedApp("notes", url = false))),
                map(at("chores", "c1")), emptyList(), mapOf(k2 to pc, k1 to OwnerSharing.LastListing(listOf(kept("chores", "c1"), kept("notes", host = null)))), before = mapOf(k2 to pc),
            ),
            Row("an answer with no computer code", mapOf("chores.t.ts.net" to stated(null, listedApp("chores"))), map(at("notes", "n1")), emptyList(), before),
            Row(
                "an answer with no computer code lists the app", mapOf(chores, "notes.t.ts.net" to stated(null, listedApp("notes"))),
                map(at("notes", "n1")), emptyList(), before + (k1 to OwnerSharing.LastListing(listOf(kept("chores", "c1"), kept("notes", "n1")))),
            ),
            Row("two answers with one code", mapOf(chores, "blog.t.ts.net" to stated(k1, listedApp("blog", "b9"))), map(at("notes", "n1")), emptyList(), before),
            Row("a new code", mapOf("chores.t.ts.net" to stated(k9, listedApp("chores", "c1"))), map(at("chores", "c1"), at("notes", "n1")), emptyList(), mapOf(k2 to pc, k9 to choresOnly)),
            Row(
                "the copy answering alone", mapOf("blog.t.ts.net" to stated(k1, listedApp("blog", "b9"))),
                map(at("chores", "c1"), at("notes", "n1", online = false), at("blog", "b9")), emptyList(), before + (k1 to OwnerSharing.LastListing(listOf(kept("blog", "b9")))),
            ),
            Row(
                "listed stopped keeps its host and node", mapOf("chores.t.ts.net" to stated(k1, listedApp("chores", "c1"), listedApp("notes", url = false))),
                map(at("notes", "n1", online = false)), emptyList(), before + (k1 to OwnerSharing.LastListing(listOf(kept("chores", "c1"), kept("notes", "n1"))))),
            Row(
                "a listing whose apps were all stopped", mapOf(chores), map(at("notes", "n1")), emptyList(), mapOf(k1 to choresOnly, k2 to pc),
                before = mapOf(k1 to OwnerSharing.LastListing(listOf(kept("chores"), kept("notes"))), k2 to pc),
            ),
            Row(
                "claimed by another computer's answer at the same node", mapOf(chores, "coach.t.ts.net" to stated(k2, listedApp("coach", "k1"), listedApp("notes", "n1"))),
                map(at("notes", "n1", online = false)), emptyList(), mapOf(k1 to choresOnly, k2 to OwnerSharing.LastListing(listOf(kept("coach", "k1"), kept("notes", "n1")))),
            ),
            Row(
                "claimed by another computer's answer, map not loaded", mapOf(chores, "coach.t.ts.net" to stated(k2, listedApp("coach", "k1"), listedApp("notes", "n2"))),
                map(at("notes", "n2"), loaded = false), emptyList(), mapOf(k1 to choresOnly, k2 to OwnerSharing.LastListing(listOf(kept("coach", "k1"), kept("notes", "n2")))),
            ),
            Row(
                "named by an answer with no code, at another node", mapOf(chores, "notes.t.ts.net" to stated(null, listedApp("notes"))),
                map(at("notes", "n2")), emptyList(), before + (k1 to OwnerSharing.LastListing(listOf(kept("chores", "c1"), kept("notes", "n1")))),
            ),
            Row(
                "listed stopped, stating a new node", mapOf("chores.t.ts.net" to stated(k1, listedApp("chores", "c1"), listedApp("notes", "n7", url = false))),
                map(at("notes", "n1")), emptyList(), before + (k1 to OwnerSharing.LastListing(listOf(kept("chores", "c1"), kept("notes", "n7"))))),
            Row(
                "an app on a host the owner's status doesn't vouch for", mapOf("chores.t.ts.net" to stated(k1, listedApp("chores", "c1"), listedApp("notes", "n1"), listedApp("blog", "b9"))),
                map(at("chores", "c1"), at("notes", "n1"), at("blog", "b9")), emptyList(),
                before + (k1 to OwnerSharing.LastListing(listOf(kept("chores", "c1"), kept("notes", "n1")))), vouching = owners - "blog.t.ts.net",
            ),
            Row(
                "the stated node online", mapOf(chores), map(at("chores", "c1"), at("notes", "n1")), emptyList(),
                before + (k1 to OwnerSharing.LastListing(listOf(kept("chores", "c1"), kept("notes", "n1")))),
            ),
            Row(
                "answered from the unpublished app's own node", mapOf("notes.t.ts.net" to stated(k1, listedApp("chores", "c1"))), map(at("chores", "c1"), at("notes", "n1")),
                emptyList(), before + (k1 to OwnerSharing.LastListing(listOf(kept("chores", "c1"), kept("notes", "n1")))),
            ),
            Row(
                "listed stopped, its last address no longer vouched for", mapOf("chores.t.ts.net" to stated(k1, listedApp("chores", "c1"), listedApp("notes", url = false))),
                map(at("chores", "c1")), emptyList(), before + (k1 to choresOnly), vouching = owners - "notes.t.ts.net",
            ),
        )
        assertEquals("every row of the table", 25, rows.size)
        // Off the table: a stored app with an address and no node never matches a name the map lacks.
        val noNode = mapOf(k1 to OwnerSharing.LastListing(listOf(kept("chores", "c1"), kept("notes"))))
        assertEquals(OwnerSharing.Unpublished(emptyList(), mapOf(k1 to choresOnly)), OwnerSharing.unpublished(noNode, mapOf(chores), map(at("chores", "c1")), phoneApps, owners))
        for (row in rows) {
            val result = OwnerSharing.unpublished(row.before, row.answers, row.map, phoneApps, row.vouching)
            assertEquals("${row.name}: gone", row.gone, result.gone)
            assertEquals("${row.name}: stored after", row.after, result.listings)
        }
    }

    /** A computer that doesn't answer, or whose answer fails, removes nothing, though another computer answers. */
    @Test
    fun testAComputerThatDoesntAnswerRemovesNothing() {
        val apps = listOf("chores", "notes", "coach").map { WebApp(name = it, startURL = URI("https://$it.t.ts.net/"), discovered = true) }
        val owners = listOf("chores", "notes", "coach").map { "$it.t.ts.net" }.toSet()
        val before = mapOf(k1 to OwnerSharing.LastListing(listOf(kept("chores", "c1"), kept("notes", "n1"))), k2 to OwnerSharing.LastListing(listOf(kept("coach", "k1"))))
        val everyNode = map(at("chores", "c1"), at("notes", "n1"), at("coach", "k1"))
        assertEquals(OwnerSharing.Unpublished(emptyList(), before), OwnerSharing.unpublished(before, emptyMap(), everyNode, apps, owners))
        assertEquals(
            OwnerSharing.Unpublished(emptyList(), before),
            OwnerSharing.unpublished(before, mapOf("coach.t.ts.net" to stated(k2, listedApp("coach", "k1"))), everyNode, apps, owners),
        )
    }

    /** A connector marks commands with backticks, which the phone would show as they are: every message it sends loses them as it's read. */
    @Test
    fun testConnectorMessagesLoseTheirBackticks() {
        assertEquals("run ovenlight doctor there", AdminAPI.errorMessage("""{"error":"run `ovenlight doctor` there"}""".toByteArray()))
        val result = AdminAPI.decode(AdminRevokeResult.decoder, """{"removed":[],"errors":["run `ovenlight doctor` there"]}""".toByteArray())
        assertEquals(listOf("Run ovenlight doctor there"), result.errors)
        assertEquals("a guest's feedback upload too", FeedbackResult.Failed("Run ovenlight doctor there."), FeedbackResult.interpret(500, """{"error":"run `ovenlight doctor` there"}""".toByteArray()))
    }

    /** A connector's warnings read as sentences on the phone, whatever the connector's own first letter. */
    @Test
    fun testConnectorWarningsStartWithACapital() {
        val removal = """{"removed":[],"errors":["removed, but saving that failed","Already a capital"]}"""
        assertEquals(
            listOf("Removed, but saving that failed", "Already a capital"),
            AdminAPI.decode(AdminRevokeResult.decoder, removal.toByteArray()).errors,
        )
        val move = """{"errors":["moved, but tagging device nSamPad failed"]}"""
        assertEquals(listOf("Moved, but tagging device nSamPad failed"), AdminAPI.decode(AdminMoveResult.decoder, move.toByteArray()).errors)
    }

    @Test
    fun testAnOverlongConnectorMessageIsDropped() {
        val long = """{"error":"G${"\u0301".repeat(100_000)}"}""".toByteArray()
        assertNull(AdminAPI.errorMessage(long))
        assertEquals(FeedbackResult.Failed(ConnectionCopy.feedbackNetwork), FeedbackResult.interpret(400, long))
        assertEquals(1000, AdminAPI.errorMessage("""{"error":"${"a".repeat(1000)}"}""".toByteArray())?.length)
    }

    @Test
    fun testGoTimestamps() {
        assertNotNull(AdminAPI.parseDate("2026-09-28T17:03:00Z"))
        assertNotNull(AdminAPI.parseDate("2026-09-28T17:03:00-04:00"))
        assertEquals(1_790_629_380.999, AdminAPI.parseDate("2026-09-28T21:03:00.999999999Z")!!.toEpochMilli() / 1000.0, 0.001)
        assertEquals(1_790_629_380.5, AdminAPI.parseDate("2026-09-28T21:03:00.5Z")!!.toEpochMilli() / 1000.0, 0.001)
        assertNull(AdminAPI.parseDate("yesterday"))
    }

    /** A year outside RFC 3339's four digits is no date: Instant holds it, but date arithmetic on it overflows. */
    @Test
    fun testADateBeyondYear9999IsNoDate() {
        assertNull(AdminAPI.parseDate("+999999999-12-31T23:59:59Z"))
        assertNull(AdminAPI.parseDate("-999999999-01-01T00:00:00Z"))
        assertNull(AdminAPI.parseDate("+10000-01-02T00:00:00Z"))
        assertEquals(253_402_300_799L, AdminAPI.parseDate("9999-12-31T23:59:59Z")!!.epochSecond)
        assertEquals(-62_167_219_200L, AdminAPI.parseDate("0000-01-01T00:00:00Z")!!.epochSecond)
        // A date Go writes in its own zone reads back from the UTC this phone saves it in.
        for (go in listOf("9999-12-31T23:00:00-05:00", "0000-01-01T01:00:00+05:00")) {
            assertNotNull(go, AdminAPI.parseDate(AdminAPI.parseDate(go)!!.toString()))
        }
    }

    // Android only from here: iOS doesn't unit test its admin client and refresh.

    @Test
    fun testAGetAsksAgainAfterNoAnswerAndAChangeIsSentOnce() = runTest {
        val sent = mutableListOf<String>()
        val client = AdminClient("echo.t.ts.net") { request ->
            sent += "${request.method} ${request.url}"
            null
        }
        assertEquals(AdminError.Unreachable, runCatching { client.guests() }.exceptionOrNull())
        assertEquals("a lost first handshake gets two more tries", 3, sent.size)
        sent.clear()
        assertEquals(AdminError.Unreachable, runCatching { client.createInvite(to = "Sam", app = "echo") }.exceptionOrNull())
        assertEquals("a change that may have arrived isn't sent again", listOf("POST https://echo.t.ts.net:8443/v1/invites"), sent)
    }

    @Test
    fun testTheConnectorsAnswers() = runTest {
        var answer = FetchResponse(403, """{"error":"the admin API is for the owner only","code":"owner_only"}""".toByteArray())
        val requests = mutableListOf<okhttp3.Request>()
        val client = AdminClient("echo.t.ts.net") { request ->
            requests += request
            answer
        }
        assertEquals(AdminError.NotOwner, runCatching { client.apps() }.exceptionOrNull())
        answer = FetchResponse(400, """{"error":"that name is taken","code":"bad_request"}""".toByteArray())
        assertEquals("That name is taken", runCatching { client.createInvite(to = "Sam", app = "echo") }.exceptionOrNull()?.message)
        answer = FetchResponse(502)
        assertEquals(
            "The Ovenlight connector on this computer returned an error (502). Run ovenlight doctor there.",
            runCatching { client.cancelInvite("i1") }.exceptionOrNull()?.message,
        )
        answer = FetchResponse(200, "<html>".toByteArray())
        assertEquals(
            "The Ovenlight connector on this computer sent a reply this version of the app doesn’t understand. Update both to the latest version.",
            runCatching { client.guests() }.exceptionOrNull()?.message,
        )
        answer = FetchResponse(200, """{"removed":[],"errors":["couldn't remove one device"]}""".toByteArray())
        assertEquals(listOf("Couldn't remove one device"), client.removeGuest(GuestPerson("p 1", "Sam", emptyList()), "echo").errors)
        val removal = requests.last()
        assertEquals("DELETE", removal.method)
        assertEquals("https://echo.t.ts.net:8443/v1/guests/p%201?app=echo&by=person", removal.url.toString())
        assertEquals("1", removal.header(AdminAPI.header))
    }

    private val appNodes = listOf("coach", "notes").joinToString(",") {
        """"$it":{"HostName":"$it","DNSName":"$it.tailabc123.ts.net.","OS":"linux","Online":true,"Tags":["tag:ovenlight-app-$it"],"ID":"node-$it"}"""
    }
    private val ownApps = listOf("coach", "notes").map { WebApp(name = it, startURL = URI("https://$it.tailabc123.ts.net/"), discovered = true) }

    /**
     * The owner signed in, with two app nodes on one computer, whose connector's admin API answers
     * with [respond]. The apps themselves answer, so the node counts as connected.
     */
    private val ownerSelf = """"Self":{"HostName":"phone","DNSName":"pixel-ab12.tailabc123.ts.net.","OS":"android","Online":true,"UserID":1},"""

    private fun TestScope.connectedOwner(clients: FakeClients = FakeClients(), peers: String = appNodes, respond: (okhttp3.Request) -> FetchResponse?): NodeManager {
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = peers)
        clients.respond = { if (it.url.port == AdminAPI.port) respond(it) else FetchResponse(404) }
        val nodes = NodeManager(
            clients, MemoryStore(), MembershipStore(File(temp.root, "Ovenlight").apply { mkdirs() }), File(temp.root, "tailscale"),
            backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, {},
        )
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertTrue(nodes.ownerIsConnected)
        return nodes
    }

    /** The Mac's two apps as its connector lists them, each with its node, or only [slugs]. */
    private fun macLists(vararg slugs: String = arrayOf("coach", "notes")) =
        slugs.joinToString(",", "[", "]") { """{"slug":"$it","name":"${it.replaceFirstChar(Char::uppercase)}","url":"https://$it.tailabc123.ts.net/","node":"node-$it"}""" }

    /** The app nodes with [slug]'s offline, as its connector closes it on unpublishing. */
    private fun closing(slug: String) =
        appNodes.replace(""""$slug","DNSName":"$slug.tailabc123.ts.net.","OS":"linux","Online":true""", """"$slug","DNSName":"$slug.tailabc123.ts.net.","OS":"linux","Online":false""")

    /** The owner's map with [slug]'s app node closed. */
    private fun offline(slug: String) = status("Running", self = ownerSelf, peers = closing(slug))

    /** An answer from the Mac, which states K1, under the header as the connector names it, not the phone's own constant. */
    private fun fromTheMac(body: String) = FetchResponse(200, body.toByteArray(), mapOf("Ovenlight-Computer" to k1))

    /**
     * What a computer listed last time outlives a restart: Ovenlight started again, and its first
     * answer leaving out an app it listed before still takes that app off this phone, its node
     * still at its name. A first answer ever still removes nothing, and signing out forgets the listing.
     */
    @Test
    fun testTheLastListingOutlivesARelaunch() = runTest {
        val clients = FakeClients()
        var listed = macLists()
        // An app taken off its computer no longer answers on its own node.
        val nodes = connectedOwner(clients) { request ->
            when {
                request.url.host.substringBefore('.') !in listed -> null
                request.url.encodedPath == "/v1/apps" -> fromTheMac(listed)
                else -> FetchResponse(200, "[]".toByteArray())
            }
        }
        val store = MemoryStore()
        val gone = mutableListOf<String>()
        val first = OwnerSharing(nodes, store, backgroundScope, { testScheduler.currentTime }, {}).apply { onUnpublished = { apps -> gone += apps.map { it.name } } }
        first.refresh(ownApps)
        assertEquals("a first answer ever removes nothing", emptyList<String>(), gone)

        listed = macLists("notes")
        clients.status[Membership.ownerID] = offline("coach")
        val restarted = OwnerSharing(nodes, store, backgroundScope, { testScheduler.currentTime }, {}).apply { onUnpublished = { apps -> gone += apps.map { it.name } } }
        restarted.refresh(ownApps)
        assertEquals(listOf("coach"), gone)

        restarted.forget()
        gone.clear()
        listed = macLists("coach")
        OwnerSharing(nodes, store, backgroundScope, { testScheduler.currentTime }, {}).apply { onUnpublished = { apps -> gone += apps.map { it.name } } }.refresh(ownApps)
        assertEquals("signed out, nothing known", emptyList<String>(), gone)
    }

    /**
     * Whether an app moved is read from the node after the answers, not from the status last
     * polled: polled, Notes is still at its node and closed, which would remove it, but the read
     * after the Mac answers without it shows no Notes, so nothing goes.
     */
    @Test
    fun testTheMapIsReadAfterTheAnswers() = runTest {
        val clients = FakeClients()
        var listed = macLists()
        val nodes = connectedOwner(clients, peers = closing("notes")) { request ->
            when {
                request.url.host.substringBefore('.') !in listed -> null
                request.url.encodedPath == "/v1/apps" -> {
                    if (listed == macLists("coach")) clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = appNodes.substringBefore(""","notes":"""))
                    fromTheMac(listed)
                }
                else -> FetchResponse(200, "[]".toByteArray())
            }
        }
        val gone = mutableListOf<String>()
        val sharing = OwnerSharing(nodes, MemoryStore(), backgroundScope, { testScheduler.currentTime }, {}).apply { onUnpublished = { apps -> gone += apps.map { it.name } } }
        sharing.refresh(ownApps)
        listed = macLists("coach")
        sharing.refresh(ownApps)
        assertTrue("the polled status still shows Notes, closed", nodes.owner.status.value?.peers.orEmpty().any { it.id == "node-notes" && !it.online })
        assertEquals(emptyList<String>(), gone)
    }

    /**
     * A Sign Out while the pass reads the map ends the pass: it writes no listing over the
     * cleared one, and Notes, which that map would have removed, stays. The map is read with no
     * suspension, so only the pass's own check after the read can end it.
     */
    @Test
    fun testASignOutWhileTheMapIsReadRemovesNothing() = runTest {
        val clients = FakeClients()
        var listed = macLists()
        var answered = false
        val nodes = connectedOwner(clients, peers = closing("notes")) { request ->
            when {
                request.url.host.substringBefore('.') !in listed -> null
                request.url.encodedPath == "/v1/apps" -> {
                    answered = listed == macLists("coach")
                    fromTheMac(listed)
                }
                else -> FetchResponse(200, "[]".toByteArray())
            }
        }
        val store = MemoryStore()
        val gone = mutableListOf<String>()
        val sharing = OwnerSharing(nodes, store, backgroundScope, { testScheduler.currentTime }, {}).apply { onUnpublished = { apps -> gone += apps.map { it.name } } }
        sharing.refresh(ownApps)
        listed = macLists("coach")
        nodes.owner.testReadsNow = {
            if (answered) {
                answered = false
                sharing.forget()
            }
            TailnetStatus.decode(offline("notes"))
        }
        sharing.refresh(ownApps)
        assertNull("Sign Out's empty listing stays", store.getString(OwnerSharing.LISTINGS_KEY))
        assertEquals(emptyList<String>(), gone)
    }

    /**
     * A computer's code is taken only in the connector's shape, five groups of four lowercase
     * hex digits, under the header the connector names.
     */
    @Test
    fun testTheComputerCodeHasOneShape() = runTest {
        var header: String? = null
        val client = AdminClient("chores.t.ts.net") { FetchResponse(200, "[]".toByteArray(), header?.let { mapOf("Ovenlight-Computer" to it) } ?: emptyMap()) }
        suspend fun code(value: String?): String? {
            header = value
            return client.apps().computer
        }
        assertEquals("0a1b-2c3d-4e5f-6789-abcd", code("0a1b-2c3d-4e5f-6789-abcd"))
        assertNull("uppercase", code("0A1B-2C3D-4E5F-6789-ABCD"))
        assertNull("four groups", code("0a1b-2c3d-4e5f-6789"))
        assertNull("six groups", code("0a1b-2c3d-4e5f-6789-abcd-ef01"))
        assertNull("no dashes", code("0a1b2c3d4e5f6789abcd"))
        assertNull("not hex", code("0a1b-2c3d-4e5f-6789-abcg"))
        assertNull("empty", code(""))
        assertNull("none", code(null))
        assertNull("no answer", OwnerSharing.computerCode(null))
    }

    /**
     * A restart whose first pass can't reach the computer keeps its saved listing, so the pass
     * that answers without an app still takes that app off this phone.
     */
    @Test
    fun testAComputerSilentAfterARelaunchStillLosesWhatItStopsListing() = runTest {
        val clients = FakeClients()
        var listed = macLists()
        var reachable = true
        val nodes = connectedOwner(clients) { request ->
            when {
                !reachable || request.url.host.substringBefore('.') !in listed -> null
                request.url.encodedPath == "/v1/apps" -> fromTheMac(listed)
                else -> FetchResponse(200, "[]".toByteArray())
            }
        }
        val store = MemoryStore()
        val gone = mutableListOf<String>()
        OwnerSharing(nodes, store, backgroundScope, { testScheduler.currentTime }, {}).refresh(ownApps)
        val restarted = OwnerSharing(nodes, store, backgroundScope, { testScheduler.currentTime }, {}).apply { onUnpublished = { apps -> gone += apps.map { it.name } } }
        reachable = false
        restarted.refresh(ownApps)
        assertEquals(emptyList<String>(), gone)
        reachable = true
        listed = macLists("notes")
        clients.status[Membership.ownerID] = offline("coach")
        restarted.refresh(ownApps)
        assertEquals(listOf("coach"), gone)
    }

    @Test
    fun testOneComputerAnswersForAllItsApps() = runTest {
        val asked = mutableListOf<String>()
        val nodes = connectedOwner { request ->
            asked += "${request.url.host}${request.url.encodedPath}"
            when (request.url.encodedPath) {
                "/v1/apps" -> FetchResponse(200, """[{"slug":"coach","name":"Coach","url":"https://coach.tailabc123.ts.net/","shareable":true},{"slug":"notes","name":"Notes","url":"https://notes.tailabc123.ts.net/"}]""".toByteArray())
                "/v1/guests" -> FetchResponse(200, """{"guests":[{"deviceId":"7","person":"p1","name":"Sam","app":"coach","claimedAt":"2026-09-28T17:05:00Z"}]}""".toByteArray())
                else -> FetchResponse(200, "[]".toByteArray())
            }
        }
        val sharing = OwnerSharing(nodes, MemoryStore(), backgroundScope, { testScheduler.currentTime }, {})
        sharing.refresh(ownApps)
        val machine = sharing.machines.value.single()
        assertEquals("coach.tailabc123.ts.net", machine.adminHost)
        assertEquals(listOf("coach", "notes"), machine.apps.map { it.slug })
        assertEquals(listOf("Sam"), machine.guests.guests.map { it.name })
        assertEquals("the other app's node isn't asked for the computer's details", listOf("coach.tailabc123.ts.net"), asked.filter { "/v1/guests" in it }.map { it.substringBefore('/') })
        assertEquals(machine to machine.apps[0], sharing.info(ownApps[0]))

        asked.clear()
        sharing.refreshIfStale(ownApps)
        assertEquals("fresh for 15 seconds", emptyList<String>(), asked)
        advanceTimeBy(15_000)
        sharing.refreshIfStale(ownApps)
        assertEquals("then asked again, through the host that answered", setOf("coach.tailabc123.ts.net"), asked.map { it.substringBefore('/') }.toSet())

        sharing.forget()
        assertEquals("signing out forgets it all", emptyList<OwnerSharing.Machine>(), sharing.machines.value)
        asked.clear()
        sharing.refreshIfStale(ownApps)
        assertTrue("and the next menu asks afresh", asked.isNotEmpty())
    }

    /**
     * Sign Out forgets the account's computers, people, invites and feedback, and a refresh under
     * way when it comes brings none of them back, so another account signed in next never sees them.
     */
    @Test
    fun testSigningOutForgetsTheAccountsPeople() = runTest {
        val clients = FakeClients()
        val nodes = connectedOwner(clients) { request ->
            when (request.url.encodedPath) {
                "/v1/apps" -> FetchResponse(200, """[{"slug":"coach","name":"Coach","url":"https://coach.tailabc123.ts.net/","shareable":true},{"slug":"notes","name":"Notes","url":"https://notes.tailabc123.ts.net/"}]""".toByteArray())
                "/v1/guests" -> FetchResponse(200, """{"guests":[{"deviceId":"7","person":"p1","name":"Sam","app":"coach","claimedAt":"2026-09-28T17:05:00Z"}],"invites":[{"id":"i1","to":"Kim","person":"p2","app":"coach","state":"sent","expires":"2026-10-04T12:00:00Z"}]}""".toByteArray())
                else -> FetchResponse(200, "[]".toByteArray())
            }
        }
        val sharing = OwnerSharing(nodes, MemoryStore(), backgroundScope, { testScheduler.currentTime }, {})
        sharing.refresh(ownApps)
        val machine = sharing.machines.value.single()
        assertEquals(listOf("Sam"), machine.guests.guests.map { it.name })
        assertEquals(listOf("Kim"), machine.guests.invites.map { it.to })

        val held = CompletableDeferred<Unit>()
        clients.beforeAnswer = { held.await() }
        val late = launch { sharing.refresh(ownApps) }
        runCurrent()
        assertTrue(sharing.isLoading.value)
        sharing.forget()
        held.complete(Unit)
        late.join()
        runCurrent()
        assertEquals("what the refresh under way read doesn't come back", emptyList<OwnerSharing.Machine>(), sharing.machines.value)
        assertFalse(sharing.isLoading.value)
        assertNull(sharing.problem.value)
    }

    @Test
    fun testARefreshThatOnlyFailedSaysWhyAndIsntFresh() = runTest {
        var asked = 0
        val nodes = connectedOwner {
            asked += 1
            null
        }
        val sharing = OwnerSharing(nodes, MemoryStore(), backgroundScope, { testScheduler.currentTime }, {})
        sharing.refresh(ownApps)
        assertEquals(emptyList<OwnerSharing.Machine>(), sharing.machines.value)
        assertEquals(AdminError.Unreachable.message, sharing.problem.value)
        val before = asked
        sharing.refreshIfStale(ownApps)
        assertTrue("the next menu asks again", asked > before)
    }

    /**
     * A computer that fails a pass, with any error, keeps what it said last, with why, and the
     * problem says it too. Its apps show offline only when it couldn't be reached.
     */
    @Test
    fun testAFailedRefreshKeepsTheMachineAsItWas() = runTest {
        var asleep = false
        var failing: FetchResponse? = null
        val nodes = connectedOwner { request ->
            if (asleep) return@connectedOwner null
            failing?.let { return@connectedOwner it }
            when (request.url.encodedPath) {
                "/v1/apps" -> FetchResponse(200, """[{"slug":"coach","name":"Coach","url":"https://coach.tailabc123.ts.net/","online":true,"shareable":true},{"slug":"notes","name":"Notes","url":"https://notes.tailabc123.ts.net/"}]""".toByteArray())
                "/v1/guests" -> FetchResponse(200, """{"guests":[{"deviceId":"7","person":"p1","name":"Sam","app":"coach","claimedAt":"2026-09-28T17:05:00Z"}]}""".toByteArray())
                else -> FetchResponse(200, "[]".toByteArray())
            }
        }
        val sharing = OwnerSharing(nodes, MemoryStore(), backgroundScope, { testScheduler.currentTime }, {})
        sharing.refresh(ownApps)
        val machine = sharing.machines.value.single()
        failing = FetchResponse(500, """{"error":"couldn't read the guest list: run `ovenlight doctor`"}""".toByteArray())
        sharing.refresh(ownApps)
        val reason = "Couldn't read the guest list: run ovenlight doctor"
        assertEquals("an error keeps it as it was, without the connector's backticks", listOf(machine.copy(problem = reason)), sharing.machines.value)
        assertEquals(reason, sharing.problem.value)
        failing = null
        asleep = true
        sharing.refresh(ownApps)
        val offline = machine.copy(apps = machine.apps.map { it.copy(online = false) }, problem = AdminError.Unreachable.message)
        assertEquals("Share and People stay while it sleeps, its apps offline", listOf(offline), sharing.machines.value)
        assertEquals(AdminError.Unreachable.message, sharing.problem.value)
        asleep = false
        sharing.refresh(ownApps)
        assertEquals(listOf(machine), sharing.machines.value)
        assertNull(sharing.problem.value)
    }

    /**
     * A computer whose listing answers while its people or feedback don't stays listed, saying
     * why, so Pilot Light gives its answer a row (OwnerComputers.admin).
     */
    @Test
    fun testAComputerWhosePeopleDontAnswerIsStillRead() = runTest {
        val nodes = connectedOwner { request ->
            when (request.url.encodedPath) {
                "/v1/apps" -> FetchResponse(200, """[{"slug":"coach","name":"Coach","url":"https://coach.tailabc123.ts.net/","shareable":true},{"slug":"notes","name":"Notes","url":"https://notes.tailabc123.ts.net/"}]""".toByteArray())
                else -> FetchResponse(500, """{"error":"couldn't read the guest list"}""".toByteArray())
            }
        }
        val sharing = OwnerSharing(nodes, MemoryStore(), backgroundScope, { testScheduler.currentTime }, {})
        sharing.refresh(ownApps)
        val machine = sharing.machines.value.single()
        assertEquals(listOf("coach", "notes"), machine.apps.map { it.slug })
        assertEquals("Couldn't read the guest list", machine.problem)
        assertEquals(machine.adminHost, OwnerComputers(nodes, sharing).admin("coach.tailabc123.ts.net"))
    }

    /**
     * A computer Tailscale lists offline, asleep most likely, isn't asked, and keeps its listing
     * as one that couldn't be reached; one that leaves the owner's computers drops out.
     */
    @Test
    fun testAnAsleepComputerKeepsItsListing() = runTest {
        val clients = FakeClients()
        var coachPublished = true
        val notesApp = """{"slug":"notes","name":"Notes","url":"https://notes.tailabc123.ts.net/"}"""
        val nodes = connectedOwner(clients) { request ->
            when (request.url.encodedPath) {
                "/v1/apps" -> FetchResponse(
                    200,
                    (if (coachPublished) """[{"slug":"coach","name":"Coach","url":"https://coach.tailabc123.ts.net/","online":true,"shareable":true},$notesApp]""" else "[$notesApp]").toByteArray(),
                )
                "/v1/guests" -> FetchResponse(200, """{"guests":[{"deviceId":"7","person":"p1","name":"Sam","app":"coach","claimedAt":"2026-09-28T17:05:00Z"}]}""".toByteArray())
                else -> FetchResponse(200, "[]".toByteArray())
            }
        }
        val sharing = OwnerSharing(nodes, MemoryStore(), backgroundScope, { testScheduler.currentTime }, {})
        sharing.refresh(ownApps)
        val machine = sharing.machines.value.single()
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = appNodes.replace(""""Online":true""", """"Online":false"""))
        advanceTimeBy(11_000)
        assertEquals("nothing online to ask", emptySet<String>(), nodes.ownersOnlineHosts)
        val asked = clients.fetched.size
        sharing.refresh(ownApps)
        assertEquals("it isn't asked", asked, clients.fetched.size)
        val asleep = machine.copy(apps = machine.apps.map { it.copy(online = false) }, problem = AdminError.Unreachable.message)
        assertEquals("its apps and people stay, offline", listOf(asleep), sharing.machines.value)

        // Coach unpublished, its node stays offline while the computer answers on Notes'.
        coachPublished = false
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = appNodes.replace(""""coach","DNSName":"coach.tailabc123.ts.net.","OS":"linux","Online":true""", """"coach","DNSName":"coach.tailabc123.ts.net.","OS":"linux","Online":false"""))
        advanceTimeBy(11_000)
        sharing.refresh(ownApps)
        assertEquals("the same computer answered through another app's host", listOf("notes.tailabc123.ts.net"), sharing.machines.value.map { it.adminHost })

        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = "")
        advanceTimeBy(11_000)
        sharing.refresh(ownApps)
        assertEquals("gone from the owner's computers, it goes", emptyList<OwnerSharing.Machine>(), sharing.machines.value)
    }

    /** On an owner node Tailnet Lock keeps out, no computer answering says to sign this phone, not that they may be asleep. */
    @Test
    fun testNoComputerAnsweringALockedOutOwnerSaysToSignIt() = runTest {
        val clients = FakeClients()
        val nodes = connectedOwner(clients) { null }
        val lockedOut = """"Health":["this node is locked out; it will not have connectivity until it is signed. For more info, see https://tailscale.com/s/locked-out"],"""
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf + lockedOut, peers = "")
        advanceTimeBy(11_000)
        assertTrue(nodes.owner.isLockedOut)
        val sharing = OwnerSharing(nodes, MemoryStore(), backgroundScope, { testScheduler.currentTime }, {})
        sharing.refresh(ownApps)
        assertEquals(ConnectionCopy.lockedOutDetail, sharing.problem.value)

        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = appNodes)
        advanceTimeBy(11_000)
        sharing.refresh(ownApps)
        assertEquals("signed, its computer asleep", AdminError.Unreachable.message, sharing.problem.value)
    }
}
