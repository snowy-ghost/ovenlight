package com.snowyghost.ovenlight

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.time.Instant
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.shadows.ShadowToast

/**
 * Sharing into an app: what a manifest declares, what an item becomes, which rows the picker
 * shows, and the one file a share rests in.
 */
@RunWith(AndroidJUnit4::class)
class ShareTests {
    private val manifestURL = URI("https://notes.tail1.ts.net/app/manifest.webmanifest")
    private val all = ShareTarget.Params(title = "title", text = "text", url = "url")
    private val folders = mutableListOf<File>()

    @After
    fun removeFolders() = folders.forEach { it.deleteRecursively() }

    private fun app(name: String = "Recipe Box", shareTarget: ShareTarget? = null, sharedBy: String? = null): WebApp {
        val host = name.lowercase().filter(Char::isLetter)
        return WebApp(name, URI("https://$host.tail1.ts.net/"), shareTarget = shareTarget, membershipID = sharedBy?.let { "m-$it" }, sharedBy = sharedBy)
    }

    private fun target(action: String = "/share", method: String = "GET", enctype: String = ShareTarget.urlencoded, params: ShareTarget.Params? = null) =
        ShareTarget(action, method, enctype, params ?: all)

    private fun request(send: ShareTarget.Send): ShareRequest = (send as? ShareTarget.Send.Request)?.request ?: throw AssertionError("no request: $send")

    private fun parsed(declared: String): ShareTarget? =
        ShareTarget.fromManifest(ovenlightJSON.parseToJsonElement(declared) as JsonObject, manifestURL)

    // What a manifest declares

    @Test
    fun testAConnectorsShareTargetIsRead() {
        val manifest = OvenlightManifest.parse(
            """
            {"name": "Recipe Box", "slug": "recipes", "icon": null, "themeColor": null, "version": 1,
             "shareTarget": {"action": "/share", "method": "POST", "enctype": "application/x-www-form-urlencoded",
                             "params": {"title": "t", "text": "x", "url": "u"}}}
            """.toByteArray(),
        )!!
        assertEquals(target(method = "POST", params = ShareTarget.Params("t", "x", "u")), manifest.shareTarget)
        val without = OvenlightManifest.parse("""{"name": "Plain", "shareTarget": null, "version": 1}""".toByteArray())!!
        assertNull(without.shareTarget)
    }

    /** An app without a connector: its action resolves against its manifest, as the connector's does. */
    @Test
    fun testAManifestsShareTargetIsReadWithoutAConnector() {
        val meta = ManifestParser.metadata("""{"share_target": {"action": "share?from=phone#x", "params": {"url": "link"}}}""".toByteArray(), manifestURL)
        assertEquals(target("/app/share?from=phone", params = ShareTarget.Params(url = "link")), meta.shareTarget)
        assertNull(ManifestParser.metadata("{}".toByteArray(), manifestURL).shareTarget)
    }

    /** Whether the picker lists an app whose manifest declares [declared], for an item with all three fields. */
    private fun listed(declared: String): Boolean {
        val app = app(shareTarget = parsed(declared))
        return !ShareRows(listOf(app), ShareItem("Soup", "Leek and potato", "https://example.com/soup"), emptySet()).isEmpty
    }

    @Test
    fun testAShareTargetAPhoneCantUseIsNone() {
        assertFalse("off origin", listed("""{"action": "https://elsewhere.example/share", "params": {"url": "url"}}"""))
        assertFalse("another host as a path", listed("""{"action": "//elsewhere.example/share", "params": {"url": "url"}}"""))
        assertFalse("no action", listed("""{"params": {"url": "url"}}"""))
        assertFalse("another method", listed("""{"action": "/share", "method": "PUT", "params": {"url": "url"}}"""))
        assertFalse("no params", listed("""{"action": "/share", "params": {}}"""))
        assertFalse("only files", listed("""{"action": "/share", "params": {"files": []}}"""))
        assertTrue(listed("""{"action": "/share", "params": {"url": "url"}}"""))
    }

    /**
     * The connector's reading is the one to agree with: a field that's there with another type
     * makes the target unusable, an empty method is no method, keys go by their case, and spaces
     * around the action aren't part of it.
     */
    @Test
    fun testAShareTargetReadsAsTheConnectorReadsIt() {
        assertFalse("empty method", listed("""{"action": "/share", "method": "", "params": {"url": "url"}}"""))
        assertFalse("numeric method", listed("""{"action": "/share", "method": 5, "params": {"url": "url"}}"""))
        assertFalse("numeric enctype", listed("""{"action": "/share", "enctype": 5, "params": {"url": "url"}}"""))
        assertFalse("numeric param", listed("""{"action": "/share", "params": {"url": 1, "text": "text"}}"""))
        assertFalse("params not an object", listed("""{"action": "/share", "params": "url"}"""))
        assertFalse("upper-case keys", listed("""{"ACTION": "/share", "Params": {"URL": "url"}}"""))
        assertEquals("padded action", "/app/share", parsed("""{"action": " share ", "params": {"url": "url"}}""")?.action)
        assertTrue("padded action", listed("""{"action": " /share ", "params": {"url": "url"}}"""))
        assertTrue("a null member is none", listed("""{"action": "/share", "method": null, "params": {"url": "url", "text": null}}"""))
    }

    /** Multipart stays as declared, for a later version, and this one sends nothing to it. */
    @Test
    fun testAMultipartTargetIsKeptAndSkipped() {
        val kept = parsed("""{"action": "/share", "method": "POST", "enctype": "multipart/form-data", "params": {"text": "body"}}""")!!
        assertEquals("multipart/form-data", kept.enctype)
        assertFalse(kept.canSend(app()))
        assertEquals(ShareTarget.Send.Unusable, kept.send(ShareItem(text = "Soup"), app()))
    }

    /** Only the app's own origin, whatever a saved target says: the action is checked as it's sent. */
    @Test
    fun testAnActionOffTheAppsOriginCantBeSent() {
        for (action in listOf("https://elsewhere.example/share", "//elsewhere.example/share", "share", "/\\elsewhere.example", "")) {
            assertFalse(action, target(action).canSend(app()))
            assertEquals(action, ShareTarget.Send.Unusable, target(action).send(ShareItem(text = "Soup"), app()))
        }
        assertTrue(target().canSend(app()))
    }

    // Old data

    /** 1.0.x's apps.json opens, and a field that doesn't read costs only that field. */
    @Test
    fun testAppsFromBeforeShareTargetsStillOpen() {
        val id = "E621E1F8-C36C-495A-93FC-0C247A3E6E5F"
        val store = "E621E1F8-C36C-495A-93FC-0C247A3E6E60"
        val old = """{"id": "$id", "name": "Notes", "startURL": "https://notes.tail1.ts.net/", "dataStoreID": "$store", "discovered": true, "isNew": false}"""
        val app = ovenlightJSON.decodeFromString(WebApp.serializer(), old)
        assertEquals("Notes", app.name)
        assertNull(app.shareTarget)
        val wrong = old.replace(""""isNew": false""", """"isNew": false, "shareTarget": "soon"""")
        assertNull(ovenlightJSON.decodeFromString(WebApp.serializer(), wrong).shareTarget)
    }

    @Test
    fun testAShareTargetIsSavedWithItsApp() {
        val saved = app(shareTarget = target(method = "POST"))
        val back = ovenlightJSON.decodeFromString(WebApp.serializer(), ovenlightJSON.encodeToString(WebApp.serializer(), saved))
        assertEquals(target(method = "POST"), back.shareTarget)
    }

    @Test
    fun testDiscoveryBringsAnAppsShareTarget() {
        val found = DiscoveredApp("notes.tail1.ts.net", OvenlightManifest(name = "Notes", shareTarget = target(), version = 1))
        val added = DiscoveryMerge.merge(listOf(found), emptyList(), emptySet())
        assertEquals(target(), added.first().shareTarget)
        val gone = found.copy(manifest = found.manifest.copy(shareTarget = null))
        assertNull("the app stopped taking shares", DiscoveryMerge.merge(listOf(gone), added, emptySet()).first().shareTarget)
    }

    // What an item becomes

    @Test
    fun testALoneWebURLInTheTextMovesToTheURL() {
        assertEquals(ShareItem(url = "https://example.com/a?b=c"), ShareItem(text = " https://example.com/a?b=c\n"))
        assertEquals("HTTP://example.com", ShareItem(text = "HTTP://example.com").url)
    }

    @Test
    fun testOtherTextStaysText() {
        for (text in listOf("see https://example.com/a", "https://example.com/a https://example.com/b", "ftp://example.com/a", "mailto:sam@example.com", "file:///etc/hosts", "https://")) {
            assertEquals(text, ShareItem(text = text).text)
            assertEquals(text, "", ShareItem(text = text).url)
        }
        assertEquals("a URL it has already", "https://example.com/b", ShareItem(text = "https://example.com/b", url = "https://example.com/a").text)
    }

    @Test
    fun testOnlyDeclaredParamsAreSent() {
        val item = ShareItem("Soup", "Good soup", "https://example.com/soup")
        val fields = target(params = ShareTarget.Params(title = "name", url = "link")).fields(item)
        assertEquals(listOf("name", "link"), fields.map { it.first })
        assertEquals(listOf("Soup", "https://example.com/soup"), fields.map { it.second })
    }

    @Test
    fun testEmptyFieldsAreLeftOut() {
        assertEquals(listOf("url"), target().fields(ShareItem(url = "https://example.com/soup")).map { it.first })
    }

    @Test
    fun testAURLWithNoParamGoesAtTheEndOfTheText() {
        val declared = target(params = ShareTarget.Params(text = "body"))
        assertEquals("Good soup https://example.com/soup", declared.fields(ShareItem(text = "Good soup", url = "https://example.com/soup")).first().second)
        assertEquals("https://example.com/soup", declared.fields(ShareItem(url = "https://example.com/soup")).first().second)
    }

    // The request

    @Test
    fun testAGETOpensTheActionWithTheFormInItsQuery() {
        val request = request(
            target(params = ShareTarget.Params("t", "x", "u")).send(ShareItem("Soup & bread", "1 + 1 = é", "https://example.com/?a=b"), app()),
        )
        assertEquals("https://recipebox.tail1.ts.net/share?t=Soup+%26+bread&x=1+%2B+1+%3D+%C3%A9&u=https%3A%2F%2Fexample.com%2F%3Fa%3Db", request.url)
        assertNull(request.body)
    }

    /**
     * A GET says it's a share, and the connector keeps no copy of the answer. `WebView.postUrl`
     * takes no headers, so a POST can't, and the connector never records one either.
     */
    @Test
    fun testAShareSaysItsAShare() {
        assertEquals(mapOf("Ovenlight-Share" to "1"), request(target().send(ShareItem(text = "Soup"), app())).headers)
        assertEquals(emptyMap<String, String>(), request(target(method = "POST").send(ShareItem(text = "Soup"), app())).headers)
    }

    @Test
    fun testAFragmentInTheActionIsLeftOut() {
        val get = request(target("/share?from=phone#top").send(ShareItem(text = "Soup"), app()))
        assertEquals("https://recipebox.tail1.ts.net/share?from=phone&text=Soup", get.url)
        val post = request(target("/share#top", method = "POST").send(ShareItem(text = "Soup"), app()))
        assertEquals("https://recipebox.tail1.ts.net/share", post.url)
    }

    @Test
    fun testAGETKeepsTheActionsOwnQuery() {
        val request = request(target("/share?from=phone").send(ShareItem(text = "Soup"), app()))
        assertEquals("https://recipebox.tail1.ts.net/share?from=phone&text=Soup", request.url)
    }

    /** `WebView.postUrl` sends it as application/x-www-form-urlencoded itself: the real pass shows the header. */
    @Test
    fun testAPOSTCarriesTheFormAsItsBody() {
        val request = request(target(method = "POST", params = ShareTarget.Params(text = "x")).send(ShareItem(text = "Soup & bread"), app()))
        assertEquals("https://recipebox.tail1.ts.net/share", request.url)
        assertArrayEquals("x=Soup+%26+bread".toByteArray(), request.body)
    }

    @Test
    fun testAGETPast8KBIsTooLong() {
        val start = "https://recipebox.tail1.ts.net/share?text=".length
        val fits = "a".repeat(ShareTarget.maxURL - start)
        assertEquals(8192, request(target().send(ShareItem(text = fits), app())).url.length)
        assertEquals(ShareTarget.Send.TooLong, target().send(ShareItem(text = fits + "a"), app()))
    }

    @Test
    fun testAPOSTPast64KBIsTooLong() {
        val post = target(method = "POST", params = ShareTarget.Params(text = "t"))
        val fits = "a".repeat(ShareTarget.maxBody - "t=".length)
        assertEquals(65536, request(post.send(ShareItem(text = fits), app())).body?.size)
        assertEquals(ShareTarget.Send.TooLong, post.send(ShareItem(text = fits + "a"), app()))
    }

    /** What intake cuts can't go out as if it were whole. */
    @Test
    fun testAnItemCutToSizeIsTooLong() {
        val huge = ShareItem(text = "a".repeat(1_000_000))
        assertEquals(ShareItem.maxFieldBytes, huge.text.encodeToByteArray().size)
        assertEquals(ShareTarget.Send.TooLong, target(method = "POST").send(huge, app()))
        assertEquals(ShareTarget.Send.TooLong, target().send(huge, app()))
    }

    /** A cut that ends in white space stays too long once the hand-off reads it back. */
    @Test
    fun testAnItemCutToSizeIsStillTooLongOnceReadBack() {
        val handoff = handoff()
        val cut = ShareItem(text = "a".repeat(65_000) + " ".repeat(2_000) + "b".repeat(1_000))
        assertEquals(ShareItem.maxFieldBytes, cut.text.encodeToByteArray().size)
        handoff.write(cut)
        assertEquals(cut, handoff.read())
        assertEquals(ShareTarget.Send.TooLong, target(method = "POST").send(handoff.read()!!, app()))
    }

    // The picker's rows

    @Test
    fun testRowsGroupByWhoseComputer() {
        val mine = app("Notes", shareTarget = target())
        val rileys = app("Recipe Box", shareTarget = target(), sharedBy = "Riley")
        val rows = ShareRows(listOf(rileys, mine), ShareItem(text = "Soup"), emptySet())
        assertEquals(listOf("Notes"), rows.own.map { it.app.name })
        assertEquals(listOf("Recipe Box"), rows.shared.map { it.app.name })
        assertEquals("Your computers", ShareCopy.ownGroup)
        assertEquals("Shared with you", ShareCopy.sharedGroup)
        assertEquals("Your computer", ShareCopy.whose(mine))
        assertEquals("Riley’s computer", ShareCopy.whose(rileys))
    }

    @Test
    fun testAnAppWhoseComputerCantBeReachedStaysAndCantBeTapped() {
        val asleep = app("Notes", shareTarget = target())
        val awake = app("Recipe Box", shareTarget = target())
        val rows = ShareRows(listOf(asleep, awake), ShareItem(text = "Soup"), setOf(asleep.id))
        assertEquals(listOf("Notes", "Recipe Box"), rows.own.map { it.app.name })
        assertEquals(listOf(true, false), rows.own.map { it.isUnreachable })
    }

    @Test
    fun testOnlyAppsThatTakeTheItemAreListed() {
        val apps = listOf(
            app("No Target"), app("Starter", shareTarget = target()).copy(starterExpires = Instant.now().plusSeconds(60)),
            app("Multipart", shareTarget = target(enctype = "multipart/form-data")),
            app("Off Origin", shareTarget = target("https://elsewhere.example/share")),
            app("Only Titles", shareTarget = target(params = ShareTarget.Params(title = "t"))),
        )
        assertTrue(ShareRows(apps, ShareItem(text = "Soup"), emptySet()).isEmpty)
        assertEquals("None of your apps accepts this yet.", ShareCopy.empty)
    }

    @Test
    fun testATitleAloneListsNoApp() {
        val links = app("Bookmarks", shareTarget = target(params = ShareTarget.Params(title = "t", url = "u")))
        assertTrue("a titled note", ShareRows(listOf(links), ShareItem("Groceries", "milk", ""), emptySet()).isEmpty)
        assertEquals("a titled link", listOf("Bookmarks"), ShareRows(listOf(links), ShareItem("Groceries", "milk", "https://a.example/"), emptySet()).own.map { it.app.name })
    }

    @Test
    fun testAShareToSomeonesAppSaysWhoCanReadIt() {
        val rileys = app("Recipe Box", sharedBy = "Riley")
        assertEquals("Send to Riley’s computer?", ShareCopy.confirmTitle(rileys))
        assertEquals("Riley runs Recipe Box and can read what you send.", ShareCopy.confirmMessage(rileys))
        val unnamed = app("Recipe Box").copy(membershipID = "m-unnamed")
        assertEquals("Send to its owner’s computer?", ShareCopy.confirmTitle(unnamed))
        assertEquals("The person who runs Recipe Box can read what you send.", ShareCopy.confirmMessage(unnamed))
        assertEquals("Its owner’s computer", ShareCopy.whose(unnamed))
        assertEquals("Its owner’s computer can’t be reached, so nothing was sent. Share it again when it’s back.", ShareCopy.cantReach(unnamed))
        assertEquals("Don’t send", ShareCopy.dontSend)
        assertEquals("Send", ShareCopy.send)
    }

    @Test
    fun testAFailedSendSaysNothingWasSent() {
        assertEquals("Riley’s computer can’t be reached, so nothing was sent. Share it again when it’s back.", ShareCopy.cantReach(app(sharedBy = "Riley")))
        assertEquals("Your computer can’t be reached, so nothing was sent. Share it again when it’s back.", ShareCopy.cantReach(app()))
        assertEquals("This is too long for Recipe Box.", ShareCopy.tooLong("Recipe Box"))
    }

    /** Once the request went the app may have it, so the words point there, not at sending again (WebViewPoolTests has when they're used). */
    @Test
    fun testTheWordsForAShareWithNoAnswer() {
        assertEquals("Ovenlight couldn’t tell whether Recipe Box got what you shared. Check Recipe Box before you share it again.", ShareCopy.noAnswer(app(sharedBy = "Riley")))
    }

    // The hand-off

    private fun handoff(): ShareHandoff {
        val directory = Files.createTempDirectory("share").toFile()
        folders += directory
        return ShareHandoff(directory)
    }

    @Test
    fun testANewShareReplacesTheOneAtRest() {
        val handoff = handoff()
        handoff.write(ShareItem(text = "Soup"))
        handoff.write(ShareItem(text = "Bread"))
        assertEquals("Bread", handoff.read()?.text)
        assertEquals("one item at most at rest", 1, handoff.directory.list()?.size)
        handoff.delete()
        assertNull(handoff.read())
    }

    /** Android's own folder for it, which auto backup and device transfers leave out. */
    @Test
    fun testAHandoffStaysOutOfBackups() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(context.noBackupFilesDir, ShareHandoff(context).directory.parentFile)
    }

    /** A write a kill cut short leaves its temporary file, which closing the picker and the sweep take with the item. */
    @Test
    fun testALeftoverTemporaryFileGoesWithTheShare() {
        val handoff = handoff()
        handoff.write(ShareItem(text = "Soup"))
        val leftover = File(handoff.directory, "item.json.${java.util.UUID.randomUUID()}.new").apply { writeText("{\"text\":\"Bread\"}") }
        handoff.delete()
        assertFalse(leftover.exists())
        assertEquals(emptyList<String>(), handoff.directory.list()?.toList())

        handoff.write(ShareItem(text = "Soup"))
        leftover.writeText("{}")
        val written = handoff.file.lastModified()
        leftover.setLastModified(written)
        handoff.sweep(written + 24 * 60 * 60 * 1000 - 1)
        assertTrue("not yet", leftover.exists())
        handoff.sweep(written + 24 * 60 * 60 * 1000)
        assertEquals(emptyList<String>(), handoff.directory.list()?.toList())
    }

    @Test
    fun testAShareGoesAfter24Hours() {
        val handoff = handoff()
        handoff.write(ShareItem(text = "Soup"))
        val written = handoff.file.lastModified()
        handoff.sweep(written + 24 * 60 * 60 * 1000 - 1)
        assertNotNull("not yet", handoff.read())
        handoff.sweep(written + 24 * 60 * 60 * 1000)
        assertNull(handoff.read())
    }

    /** A share past its time never shows, and one in time shows only as the root asks, past the lock. */
    @Test
    fun testAStaleShareNeverShowsItsPicker() {
        val handoff = handoff()
        handoff.write(ShareItem(text = "Soup"))
        assertTrue(handoff.file.setLastModified(System.currentTimeMillis() - 25 * 60 * 60 * 1000))
        val router = Router()
        router.shareMayShow(handoff)
        assertNull(router.shareItem.value)
        assertNull(router.sheet.value)
    }

    /** A picker left up past the share's time goes with it, rather than staying with rows that send nothing. */
    @Test
    fun testAPickerLeftPastItsTimeCloses() {
        val handoff = handoff()
        val item = ShareItem(text = "Soup")
        handoff.write(item)
        val router = Router()
        router.shareMayShow(handoff)
        assertEquals("share", router.sheet.value?.id)
        assertTrue(handoff.file.setLastModified(System.currentTimeMillis() - 25 * 60 * 60 * 1000))
        router.shareMayShow(handoff)
        assertNull(router.sheet.value)
    }

    @Test
    fun testAShareWaitingOpensThePicker() {
        val handoff = handoff()
        handoff.write(ShareItem(text = "Soup"))
        val router = Router()
        router.shareMayShow(handoff)
        assertEquals("Soup", router.shareItem.value?.text)
        assertEquals("share", router.sheet.value?.id)
    }

    /** A new share with the picker up takes the old one's place there, and closing deletes it. */
    @Test
    fun testANewShareTakesThePlaceOfTheOneInThePicker() {
        val handoff = handoff()
        handoff.write(ShareItem(text = "Soup"))
        val router = Router()
        router.shareMayShow(handoff)
        handoff.write(ShareItem(text = "Bread"))
        router.shareMayShow(handoff)
        assertEquals("Bread", router.shareItem.value?.text)
        assertEquals("share", router.sheet.value?.id)
        router.shareClosed(handoff)
        assertNull(router.shareItem.value)
        assertNull("closing the picker deletes the item, sent or not", handoff.read())
    }

    /** The hold's end looks again ([AppModel.shareMayShow]). */
    @Test
    fun testAShareWaitsForASheetWithWorkInIt() {
        val handoff = handoff()
        handoff.write(ShareItem(text = "Soup"))
        var held = true
        val router = Router(holdsScreen = { held })
        router.shareMayShow(handoff)
        assertNull(router.sheet.value)
        held = false
        router.shareMayShow(handoff)
        assertEquals("share", router.sheet.value?.id)
    }

    /** A notice queued under the picker comes up after the app a send opens closes, not over it. */
    @Test
    fun testAnAppTheSendOpensComesBeforeANoticeQueuedUnderThePicker() {
        val router = Router()
        val app = app()
        router.present(RootSheet.Share)
        router.sheetAppeared()
        var noticeShown = false
        router.afterClear { noticeShown = true }
        router.open(app)
        router.sheetDismissed()
        assertEquals(app.id, router.openApp.value?.id)
        assertFalse("the notice came up with the app", noticeShown)
        router.openApp.value = null
        router.appDismissed()
        assertTrue(noticeShown)
    }

    /** A share that arrives with an app open asks for its picker twice, and the picker shows once. */
    @Test
    fun testASharePresentedTwiceOverAClosingAppShowsOnce() {
        val router = Router()
        val app = app()
        router.open(app)
        router.appAppeared()
        router.present(RootSheet.Share)
        router.present(RootSheet.Share)
        router.appDismissed()
        assertEquals(RootSheet.Share.id, router.sheet.value?.id)
        router.sheetAppeared()
        router.sheet.value = null
        router.sheetDismissed()
        assertNull("a second picker came up with nothing to send", router.sheet.value)
    }

    @Test
    fun testTheLastOpenUnderAClosingSheetWins() {
        val router = Router()
        val first = app("Recipe Box")
        val second = app("Notes")
        router.present(RootSheet.Settings())
        router.sheetAppeared()
        router.open(first)
        router.open(second)
        router.sheetDismissed()
        assertEquals(second.id, router.openApp.value?.id)
        router.appAppeared()
        router.openApp.value = null
        router.appDismissed()
        assertNull("the first app opened as the second closed", router.openApp.value)
    }

    @Test
    fun testANoticeWaitsForASheetQueuedWithIt() {
        val router = Router()
        val app = app()
        router.open(app)
        router.appAppeared()
        var noticeShown = false
        router.afterClear { noticeShown = true }
        val settings = RootSheet.Settings()
        router.present(settings)
        router.appDismissed()
        assertEquals(settings.id, router.sheet.value?.id)
        assertFalse("the notice came up with the sheet", noticeShown)
        router.sheetAppeared()
        router.sheet.value = null
        router.sheetDismissed()
        assertTrue(noticeShown)
    }

    /** A link held for a sheet with work in it still goes when the sheet closes. The share's file stays, for the next look. */
    @Test
    fun testAShareWaitingLeavesAHeldInviteAlone() {
        val handoff = handoff()
        handoff.write(ShareItem(text = "Soup"))
        var held = true
        val router = Router(holdsScreen = { held })
        router.heldLink = { router.handle(URI("ovenlight://join?invite=1")) }
        router.shareMayShow(handoff)
        held = false
        assertTrue(router.holdEnded())
        assertEquals(true, router.sheet.value?.id?.startsWith("join"))
        assertEquals("Soup", handoff.read()?.text)
    }

    /** An answer from the computer arriving after the picker closed sends nothing. */
    @Test
    fun testASharePickerClosingMeanwhileSendsNothing() {
        val item = ShareItem(text = "Soup")
        val handoff = handoff()
        handoff.write(item)
        val router = Router()
        router.shareItem.value = item
        router.present(RootSheet.Share)
        val app = app()
        assertNotNull(router.mayStillSend(item, app, listOf(app), handoff))
        assertNull(router.mayStillSend(ShareItem(text = "Bread"), app, listOf(app), handoff))
        router.sheet.value = null
        assertEquals(item, router.shareItem.value)
        assertNull(router.mayStillSend(item, app, listOf(app), handoff))
    }

    /**
     * An app that leaves the list while its computer is asked (access ended, the owner
     * forgotten) gets nothing: no page, which would make its data store again, and no app
     * opening. One still listed goes as it's listed now.
     */
    @Test
    fun testAnAppGoneWhileItsComputerIsAskedGetsNothing() {
        val item = ShareItem(text = "Soup")
        val handoff = handoff()
        handoff.write(item)
        val router = Router()
        router.shareItem.value = item
        router.present(RootSheet.Share)
        val asked = app(shareTarget = target())
        val renamed = asked.copy(name = "Recipes", shareTarget = target(action = "/notes/new"))
        assertEquals(renamed, router.mayStillSend(item, asked, listOf(renamed), handoff))
        assertNull(router.mayStillSend(item, asked, listOf(app("Notes")), handoff))
    }

    /** A newer share lands while the first's computer is being asked: sending the first would delete the second's file unseen. */
    @Test
    fun testASecondShareLandingMeanwhileIsNotDeletedBySending() {
        val item = ShareItem(text = "Soup")
        val handoff = handoff()
        handoff.write(item)
        val router = Router()
        router.shareItem.value = item
        router.present(RootSheet.Share)
        handoff.write(ShareItem(text = "Bread"))
        val app = app()
        assertNull(router.mayStillSend(item, app, listOf(app), handoff))
    }

    // What comes in from outside (Android's: the iPhone's extension only ever gets a share)

    private val ownPackage = "com.snowyghost.ovenlight"

    private fun send(text: String? = "Soup", type: String? = "text/plain") = Intent(Intent.ACTION_SEND).apply {
        this.type = type
        text?.let { putExtra(Intent.EXTRA_TEXT, it) }
    }

    @Test
    fun testAShareOfTextTakesItsTextSubjectAndLink() {
        val item = ShareActivity.intake(send("https://example.com/soup").putExtra(Intent.EXTRA_SUBJECT, "Soup"))
        assertEquals(ShareActivity.Intake.Text(ShareItem("Soup", url = "https://example.com/soup")), item)
    }

    @Test
    fun testOnlyASendOfTextIsTaken() {
        val nothing = ShareActivity.Intake.Nothing
        assertEquals("another action", nothing, ShareActivity.intake(send().setAction(Intent.ACTION_SEND_MULTIPLE)))
        assertEquals("a view", nothing, ShareActivity.intake(send().setAction(Intent.ACTION_VIEW)))
        assertEquals("an image", nothing, ShareActivity.intake(send(type = "image/png")))
        assertEquals("no type", nothing, ShareActivity.intake(send(type = null)))
        assertEquals("nothing in it", nothing, ShareActivity.intake(send(null)))
        assertEquals("only spaces", nothing, ShareActivity.intake(send("  ")))
        assertEquals("a title alone", nothing, ShareActivity.intake(send(null).putExtra(Intent.EXTRA_SUBJECT, "Soup")))
    }

    @Test
    fun testAShareNamingAFileOrOurOwnFilesIsRefused() {
        val refused = listOf("file:///data/data/$ownPackage/files/Ovenlight/apps.json", "content://$ownPackage.downloads/x", "content://$ownPackage.captures/x")
        val file = ShareActivity.Intake.File
        for (uri in refused.map(Uri::parse)) {
            assertEquals("stream $uri", file, ShareActivity.intake(send().putExtra(Intent.EXTRA_STREAM, uri)))
            assertEquals("data $uri", file, ShareActivity.intake(send().setDataAndType(uri, "text/plain")))
        }
        assertEquals("another app's file", file, ShareActivity.intake(send().putExtra(Intent.EXTRA_SUBJECT, "March export").putExtra(Intent.EXTRA_STREAM, Uri.parse("content://elsewhere/x"))))
        assertEquals("another app's file as data", file, ShareActivity.intake(send().setDataAndType(Uri.parse("content://elsewhere/x"), "text/plain")))
        assertEquals("a csv", ShareActivity.Intake.Nothing, ShareActivity.intake(send(type = "text/csv")))
        fun text(intent: Intent) = (ShareActivity.intake(intent) as? ShareActivity.Intake.Text)?.item?.text
        assertEquals("a text share's preview image", "Soup", text(send().apply { clipData = ClipData.newRawUri(null, Uri.parse("content://elsewhere/thumb")) }))
        assertEquals("plain text named another way", "Soup", text(send(type = "Text/Plain; charset=utf-8")))
    }

    /** A .txt from Files is typed as text is, so the row is there, and it's told what Ovenlight takes. */
    @Test
    fun testATextFileIsToldLinksAndTextOnly() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = Uri.parse("content://com.android.externalstorage.documents/document/primary%3Anotes.txt")
        val intent = Intent(context, ShareActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, file)
        Robolectric.buildActivity(ShareActivity::class.java, intent).create()
        assertEquals(ShareCopy.notFiles, ShadowToast.getTextOfLatestToast())
        assertNull(ShareHandoff(context).read())
    }

    /**
     * Android only: a share of text with nothing in it isn't told it's a file, or to share it again, since
     * the sending app put nothing in it: it's told Ovenlight found no link or text.
     */
    @Test
    fun testAnEmptyTextShareIsNotCalledAFile() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(context, ShareActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "  ").putExtra(Intent.EXTRA_SUBJECT, "Empty note")
        Robolectric.buildActivity(ShareActivity::class.java, intent).create()
        assertEquals(ShareCopy.noLinkOrText, ShadowToast.getTextOfLatestToast())
        assertNull(ShareHandoff(context).read())
    }

    /** The share sheet offers Ovenlight for text, not for a text file of another kind. */
    @Test
    fun testOnlyPlainTextFindsTheShareRow() {
        val packages = ApplicationProvider.getApplicationContext<Context>().packageManager
        fun offered(type: String) = packages.queryIntentActivities(Intent(Intent.ACTION_SEND).setType(type).addCategory(Intent.CATEGORY_DEFAULT), 0)
            .any { it.activityInfo.name == ShareActivity::class.java.name }
        assertTrue("text", offered("text/plain"))
        assertFalse("a contact", offered("text/x-vcard"))
        assertFalse("a csv", offered("text/csv"))
    }
}
