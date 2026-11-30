package com.snowyghost.ovenlight

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import org.robolectric.annotation.GraphicsMode

/** A registry with no network, no web views and no icons, as the iOS tests make one, whose closing of an app's web view [discarding] stands in for, and the clearing and deleting of its data store [wiping]. */
internal fun offlineRegistry(dir: File, forgetting: suspend (WebApp) -> Unit = {}, discarding: (UUID) -> Unit = {}, wiping: (String) -> Unit = {}) = AppRegistry(
    directory = dir,
    session = { null },
    webData = object : AppRegistry.WebData {
        override fun discard(app: UUID) = discarding(app)
        override suspend fun forget(app: WebApp) = forgetting(app)
        override suspend fun clear(store: UUID) = wiping("clear $store")
        override suspend fun delete(store: UUID) = wiping("delete $store")
        override suspend fun stores() = emptyList<UUID>()
    },
    iconPNG = { null },
    scope = CoroutineScope(Dispatchers.Unconfined),
)

class AppRegistryTests {
    @get:Rule
    val temp = TemporaryFolder()
    private val dir: File get() = temp.root

    /** An app added by its address stays when its computer stops publishing it, whether discovery found it after it was added or before. */
    @Test
    fun testAnAppAddedByItsAddressOutlivesUnpublishing() = runTest {
        val registry = offlineRegistry(dir)
        val notes = "notes.tail0000.ts.net"
        val chores = "chores.tail0000.ts.net"
        registry.add(URI("https://$notes/"))
        registry.mergeDiscovered(listOf(DiscoveredApp(notes, OvenlightManifest(name = "Notes", version = 1)), DiscoveredApp(chores, OvenlightManifest(name = "Chores", version = 1))))
        registry.add(URI("https://$chores/"))
        assertEquals("both are a connector's apps", listOf(true, true), registry.apps.map { it.discovered })
        val code = "aaaa-1111-aaaa-1111-aaaa"
        val slugs = listOf("notes", "chores", "desk")
        val before = mapOf(code to OwnerSharing.LastListing(slugs.map { OwnerSharing.LastListing.ListedApp(it, "$it.tail0000.ts.net", "node-$it") }))
        val answers = mapOf("desk.tail0000.ts.net" to OwnerSharing.Answer(code, EachDecoded(listOf(AdminApp(slug = "desk", name = "desk", url = "https://desk.tail0000.ts.net/", online = true, node = "node-desk")))))
        // Each still at the node its computer stated, closed, as it would be for an app that went.
        val map = TailnetStatus.decode(
            status(
                "Running",
                self = """"Self":{"HostName":"phone","DNSName":"phone.tail0000.ts.net.","OS":"android","Online":true,"UserID":1},""",
                peers = slugs.joinToString(",") { """"$it":{"HostName":"$it","DNSName":"$it.tail0000.ts.net.","OS":"linux","Online":${it == "desk"},"ID":"node-$it"}""" },
                suffix = "tail0000.ts.net",
            ),
        )
        val owners = slugs.map { "$it.tail0000.ts.net" }.toSet()
        assertEquals("an app added by its address went", emptyList<WebApp>(), OwnerSharing.unpublished(before, answers, map, registry.apps, owners).gone)
        assertEquals("the mark is saved", listOf(true, true), offlineRegistry(dir).apps.map { it.addedByAddress })
    }

    /** A write the process died in leaves its temporary file, which the next launch's load of that list or of the icons removes. */
    @Test
    fun testALaunchRemovesTheTemporaryFilesAWriteLeft() {
        val icon = File(dir, "icons/${UUID.randomUUID()}.png")
        val kept = listOf(File(dir, "apps.json"), icon, File(dir, "notes.new"))
        val left = listOf("apps.json", "dismissed-hosts.json", "memberships.json", "icons/${icon.name}")
            .map { File(dir, "$it.${UUID.randomUUID()}.new") }
        for (file in kept + left) {
            file.parentFile?.mkdirs()
            file.writeText("[]")
        }
        offlineRegistry(dir)
        MembershipStore(dir)
        assertEquals(emptyList<File>(), left.filter { it.exists() })
        assertEquals(kept, kept.filter { it.exists() })
    }

    /** An app's slug is kept only as the connector names one, from ovenlight.json, an invite or the saved list, so no computer can grow the file every launch reads. */
    @Test
    fun testASlugTheConnectorWouldntNameIsNotSaved() {
        val longest = "a".repeat(63)
        val kept = listOf("echo-board", "a", longest)
        val dropped = listOf("Coach", "a b", "echo\n", "-a", "a_b", longest + "a")
        fun manifest(slug: String) = OvenlightManifest.parse(
            JsonObject(mapOf("name" to JsonPrimitive("A"), "version" to JsonPrimitive(1), "slug" to JsonPrimitive(slug))).toString().toByteArray(),
        )?.slug
        fun saved(slug: String) = ovenlightJSON.decodeFromJsonElement(
            WebApp.serializer(),
            JsonObject(
                mapOf(
                    "id" to JsonPrimitive(UUID.randomUUID().toString()), "startURL" to JsonPrimitive("https://a.tailabc123.ts.net/"),
                    "dataStoreID" to JsonPrimitive(UUID.randomUUID().toString()), "slug" to JsonPrimitive(slug),
                ),
            ),
        ).slug
        val registry = offlineRegistry(dir)
        fun shared(slug: String) = registry.addShared("A", "${UUID.randomUUID()}.taildef456.ts.net", slug, "m1", "Riley")?.slug
        for (slug in kept) assertEquals(listOf(slug, slug, slug), listOf(manifest(slug), saved(slug), shared(slug)))
        for (slug in dropped) assertEquals(slug, listOf(null, null, null), listOf(manifest(slug), saved(slug), shared(slug)))
    }

    /** Add app with a host already listed returns that app, which Add app then opens, rather than a second tile. */
    @Test
    fun testAddingAnAppAlreadyListedOpensIt() {
        val registry = offlineRegistry(dir)
        val notes = registry.add(URI("https://notes.tailabc123.ts.net/"))
        assertEquals(notes, registry.add(URI("https://Notes.TailABC123.ts.net/")))
        assertEquals(listOf(notes), registry.apps)
        val shared = registry.addShared("Echo", "echo.taildef456.ts.net", "echo", "m1", "Riley")
        assertTrue("a shared app at the host isn't the owner's", registry.add(URI("https://echo.taildef456.ts.net/")) != shared)
        assertEquals(3, registry.apps.size)
    }

    @Test
    fun testStartsEmptyAndPersistsChanges() {
        val first = offlineRegistry(dir)
        assertEquals(emptyList<WebApp>(), first.apps)
        val app = first.add(URI("https://notes.example.com/"))
        first.rename(app.id, "Notes")

        val second = offlineRegistry(dir)
        assertEquals(listOf("Notes"), second.apps.map { it.name })
        assertEquals(app.dataStoreID, second.apps[0].dataStoreID)
    }

    /**
     * A shared app that couldn't be saved isn't added, so its claim can wait for a save that
     * works, and one already listed is saved again when its claim comes back.
     */
    @Test
    fun testAFailedRegistrySaveFailsTheAdd() {
        val registry = offlineRegistry(dir)
        assertNotNull(registry.addShared("Echo Board", "echo-board.taildef456.ts.net", "echo-board", "m1", "Riley"))
        dir.setWritable(false)
        try {
            assertNull("the add says it wasn't saved", registry.addShared("Notes", "notes.taildef456.ts.net", "notes", "m1", "Riley"))
            assertEquals("nor is it listed", listOf("Echo Board"), registry.apps.map { it.name })
            assertNull("one already listed is saved too", registry.addShared("Echo Board", "echo-board.taildef456.ts.net", "echo-board", "m1", "Riley"))
        } finally {
            dir.setWritable(true)
        }
        assertEquals(listOf("Echo Board"), offlineRegistry(dir).apps.map { it.name })
        assertNotNull(registry.addShared("Notes", "notes.taildef456.ts.net", "notes", "m1", "Riley"))
        assertEquals(listOf("Echo Board", "Notes"), offlineRegistry(dir).apps.map { it.name })
    }

    @Test
    fun testDiscoveredAppsPersistAndRemovedOnesStayRemoved() = runTest {
        val coach = DiscoveredApp(
            "interview-coach.tailabc123.ts.net",
            OvenlightManifest(name = "Interview Coach", icon = "/icon-512.png", version = 1),
        )

        val registry = offlineRegistry(dir)
        registry.mergeDiscovered(listOf(coach))
        assertEquals(listOf("Interview Coach"), registry.apps.map { it.name })
        assertTrue(registry.apps[0].discovered)
        registry.remove(registry.apps[0].id)
        registry.mergeDiscovered(listOf(coach))
        assertEquals(emptyList<WebApp>(), registry.apps)

        val reopened = offlineRegistry(dir)
        reopened.mergeDiscovered(listOf(coach))
        assertEquals("a removed app must not come back after relaunch", emptyList<WebApp>(), reopened.apps)
        reopened.add(URI("https://interview-coach.tailabc123.ts.net/"))
        assertEquals("adding it by hand brings it back", 1, reopened.apps.size)
    }

    @Test
    fun testRemovedHostsAreSavedEvenWhenTheAppsCantBe() = runTest {
        val registry = offlineRegistry(dir)
        val app = registry.add(URI("https://notes.tailabc123.ts.net/"))
        val file = File(dir, "apps.json")
        assertTrue(file.delete())
        assertTrue(file.mkdir()) // nothing can be written there

        registry.remove(app.id)
        val dismissed = ovenlightJSON.decodeFromString<List<String>>(File(dir, "dismissed-hosts.json").readText())
        assertEquals(listOf("notes.tailabc123.ts.net"), dismissed)
    }

    /**
     * A removal whose list didn't save keeps the app's data store, since the next launch lists the
     * app again; once a later save drops it, the launch sweep deletes the store. A removal that
     * saved deletes it at once.
     */
    @Test
    fun testRemoveKeepsTheStoreWhenTheListDidNotSave() = runTest {
        val wiped = mutableListOf<UUID>()
        val stores = mutableListOf<UUID>()
        fun registry() = AppRegistry(
            dir, session = { null },
            webData = object : AppRegistry.WebData {
                override fun discard(app: UUID) {}
                override suspend fun clear(store: UUID) { wiped += store }
                override suspend fun delete(store: UUID) { wiped += store; stores -= store }
                override suspend fun stores() = stores.toList()
            },
            iconPNG = { null }, scope = CoroutineScope(Dispatchers.Unconfined),
        )
        val registry = registry()
        val notes = registry.add(URI("https://notes.tailabc123.ts.net/"))
        stores += notes.dataStoreID
        val file = File(dir, "apps.json")
        assertTrue(file.delete())
        assertTrue(file.mkdir()) // nothing can be written there
        registry.remove(notes.id)
        assertEquals("the list didn't save", emptyList<UUID>(), wiped)

        assertTrue(file.delete())
        val chores = registry.add(URI("https://chores.tailabc123.ts.net/"))
        val relaunched = registry()
        assertEquals(listOf("chores.tailabc123.ts.net"), relaunched.apps.map { it.host })
        relaunched.sweepUnusedDataStores()
        assertEquals("the sweep after a save that dropped it", listOf(notes.dataStoreID), wiped)

        wiped.clear()
        relaunched.remove(chores.id)
        assertEquals("a removal that saved", listOf(chores.dataStoreID, chores.dataStoreID), wiped)
    }

    /** The launch's sweep removes the data stores no app uses, and keeps the ones an app does. */
    @Test
    fun testTheSweepRemovesOnlyTheStoresNoAppUses() = runTest {
        val stores = mutableListOf(UUID.randomUUID())
        val registry = AppRegistry(
            dir, session = { null },
            webData = object : AppRegistry.WebData {
                override fun discard(app: UUID) {}
                override suspend fun clear(store: UUID) {}
                override suspend fun delete(store: UUID) { stores -= store }
                override suspend fun stores() = stores.toList()
            },
            iconPNG = { null }, scope = CoroutineScope(Dispatchers.Unconfined),
        )
        val app = registry.add(URI("https://notes.tailabc123.ts.net/"))
        stores += app.dataStoreID
        registry.sweepUnusedDataStores()
        assertEquals(listOf(app.dataStoreID), stores)
    }

    @Test
    fun testRemovingAnAppOrClearingItsDataDeletesItsWaitingDownloads() = runTest {
        val registry = offlineRegistry(dir)
        val apps = listOf("removed", "cleared", "kept").map { registry.add(URI("https://$it.example.com/")) }
        val files = apps.map { app ->
            File(temp.newFolder(), "notes.txt").also {
                it.writeText(app.name)
                assertTrue(DownloadShelf.add(app.id, it))
            }
        }
        val (removed, cleared, kept) = apps

        registry.remove(removed.id)
        registry.clearData(cleared.id)
        assertNull(DownloadShelf.waiting.value[removed.id])
        assertNull(DownloadShelf.waiting.value[cleared.id])
        assertEquals(listOf(false, false, true), files.map { it.parentFile!!.exists() })
        assertEquals(listOf(files[2]), DownloadShelf.waiting.value[kept.id]?.map { it.file })
        DownloadShelf.drop(kept.id)
    }

    @Test
    fun testAMissingFileIsEmptyAndSaves() {
        val registry = offlineRegistry(dir)
        assertFalse(registry.loadFailed)
        registry.add(URI("https://notes.example.com/"))
        assertTrue(File(dir, "apps.json").exists())
        val unknown = UUID.randomUUID()
        assertEquals(listOf(unknown), registry.unusedDataStores(listOf(registry.apps[0].dataStoreID, unknown)))
    }

    @Test
    fun testAnUnreadableFileIsNeverSavedOverOrSwept() {
        val file = File(dir, "apps.json")
        val corrupt = "{\"truncated".toByteArray()
        file.writeBytes(corrupt)

        val registry = offlineRegistry(dir)
        assertTrue(registry.loadFailed)
        assertEquals("every store would look unused", emptyList<UUID>(), registry.unusedDataStores(listOf(UUID.randomUUID())))
        registry.add(URI("https://notes.example.com/"))
        assertArrayEquals("nothing is saved over the file", corrupt, file.readBytes())

        // Once the file reads, the reload replaces the guesswork.
        temp.newFolder().let { other ->
            val saved = offlineRegistry(other)
            saved.add(URI("https://coach.example.com/"))
            file.writeText(ovenlightJSON.encodeToString(ListSerializer(WebApp.serializer()), saved.apps))
            registry.reloadIfFailed()
            assertFalse(registry.loadFailed)
            assertEquals(saved.apps, registry.apps)
        }
    }

    /** An address saved as it was typed, before Add App wrote it as WebView reports it, reads as WebView would report it. */
    @Test
    fun testAStartPageSavedAsTypedReadsAsWebViewWritesIt() {
        File(dir, "apps.json").writeText("""[{"id":"${UUID.randomUUID()}","name":"Notes","startURL":"https://Notes.tail1234.ts.net","dataStoreID":"${UUID.randomUUID()}"}]""")
        assertEquals(URI("https://notes.tail1234.ts.net/"), offlineRegistry(dir).apps.single().startURL)
    }

    @Test
    fun testDecodesEachAppOnItsOwnAndFillsInWhatsMissing() {
        val json = """
        [{"id": "${UUID.randomUUID()}", "startURL": "https://coach.tailabc123.ts.net/", "dataStoreID": "${UUID.randomUUID()}",
          "name": "Coach", "themeColorHex": 7, "futureField": {"a": 1}},
         {"name": "No ID", "startURL": "https://broken.example.com/"},
         "not an app"]
        """
        File(dir, "apps.json").writeText(json)
        val registry = offlineRegistry(dir)
        assertFalse(registry.loadFailed)
        assertEquals(listOf("Coach"), registry.apps.map { it.name })
        assertEquals(null, registry.apps[0].themeColorHex)
        assertFalse(registry.apps[0].discovered || registry.apps[0].isNew)

        // What it couldn't read may be another build's app, with a data store of its own.
        assertFalse(registry.readInFull)
        assertEquals("no store is swept", emptyList<UUID>(), registry.unusedDataStores(listOf(UUID.randomUUID())))
        registry.add(URI("https://notes.example.com/"))
        val saved = ovenlightJSON.parseToJsonElement(File(dir, "apps.json").readText()) as JsonArray
        assertEquals("the two it read, then the two it didn't, as they were", 4, saved.size)
        assertEquals("No ID", ((saved[2] as? JsonObject)?.get("name") as? JsonPrimitive)?.content)
        assertEquals(JsonPrimitive("not an app"), saved[3])
        val reopened = offlineRegistry(dir)
        assertEquals(listOf("Coach", "notes.example.com"), reopened.apps.map { it.name })
        assertFalse(reopened.readInFull)
    }

    /** Android only: an icon that couldn't be written is fetched again, and no icon is fetched before its node can carry it. */
    @Test
    fun testAnIconIsSavedOnlyWhenWrittenAndFetchedOnlyWhenReachable() = runTest {
        var fetches = 0
        val registry = AppRegistry(
            dir, session = { { _ -> fetches += 1; FetchResponse(200, "icon".toByteArray()) } },
            webData = object : AppRegistry.WebData {
                override fun discard(app: UUID) {}
                override suspend fun clear(store: UUID) {}
                override suspend fun delete(store: UUID) {}
                override suspend fun stores() = emptyList<UUID>()
            },
            iconPNG = { it }, scope = backgroundScope,
        )
        val coach = DiscoveredApp("coach.tailabc123.ts.net", OvenlightManifest(name = "Coach", icon = "/icon.png", version = 1))
        assertTrue(registry.iconsDirectory.delete())
        registry.iconsDirectory.writeText("in the way")
        registry.mergeDiscovered(listOf(coach))
        assertEquals(1, fetches)
        assertNull("nothing was written", registry.apps.single().iconFile)

        assertTrue(registry.iconsDirectory.delete())
        assertTrue(registry.iconsDirectory.mkdirs())
        registry.refreshAllMissingIcons { false }
        assertEquals("its node isn't connected", 1, fetches)
        registry.mergeDiscovered(listOf(coach))
        val app = registry.apps.single()
        assertEquals("${app.id.toString().uppercase()}.png", app.iconFile)
        assertArrayEquals("icon".toByteArray(), registry.iconFile(app)!!.readBytes())
    }

    /**
     * Coming to the front looks again for each missing icon. A connector's app with none stops
     * after its manifest when coming to the front, and a manifest that changes nothing writes
     * nothing.
     */
    @Test
    fun testARefreshThatChangesNothingSavesNothing() = runTest {
        val fetched = mutableListOf<String>()
        var manifest = """{"name":"Coach","version":1}"""
        val registry = AppRegistry(
            dir, session = { { url -> fetched += url.path; FetchResponse(200, manifest.toByteArray()) } },
            webData = object : AppRegistry.WebData {
                override fun discard(app: UUID) {}
                override suspend fun clear(store: UUID) {}
                override suspend fun delete(store: UUID) {}
                override suspend fun stores() = emptyList<UUID>()
            },
            iconPNG = { it }, scope = backgroundScope,
        )
        registry.mergeDiscovered(listOf(DiscoveredApp("coach.tailabc123.ts.net", OvenlightManifest(name = "Coach", version = 1))))
        val saved = File(dir, "apps.json")
        assertTrue(saved.delete())
        registry.refreshAllMissingIcons { true }
        assertEquals("the manifest only, not the start page", listOf(OvenlightManifest.path), fetched)
        assertFalse("nothing was saved", saved.exists())

        manifest = """{"name":"Coach","themeColor":"#336699","version":1}"""
        registry.refreshAllMissingIcons { true }
        assertEquals("#336699", registry.apps.single().themeColorHex)
        assertTrue("a change is saved", saved.exists())

        // Refresh icon reads the page too: an icon added since the connector last read it isn't in its manifest yet.
        fetched.clear()
        registry.refreshMetadata(registry.apps.single().id, refetchIcon = true)
        assertEquals(listOf(OvenlightManifest.path, "/"), fetched)
    }

    /**
     * Android only: a connector's app takes its share target from its ovenlight.json alone. Its
     * page, read for an icon the connector didn't name, gives no share target, theme color or name.
     */
    @Test
    fun testAConnectorAppsShareTargetComesOnlyFromItsOvenlightJSON() = runTest {
        val url = URI("https://coach.tailabc123.ts.net/")
        File(dir, "apps.json").writeText(ovenlightJSON.encodeToString(ListSerializer(WebApp.serializer()), listOf(WebApp(name = "Coach", startURL = url, discovered = true))))
        val registry = AppRegistry(
            dir,
            session = {
                { url ->
                    val body = when (url.path) {
                        OvenlightManifest.path -> """{"name":"Coach","version":1}"""
                        "/manifest.json" -> """{"name":"Other","theme_color":"#e05a00","share_target":{"action":"/share","params":{"url":"link"}}}"""
                        "/icon.png" -> "icon"
                        else -> """<title>Other</title><link rel="manifest" href="/manifest.json"><link rel="apple-touch-icon" href="/icon.png">"""
                    }
                    FetchResponse(200, body.toByteArray())
                }
            },
            webData = object : AppRegistry.WebData {
                override fun discard(app: UUID) {}
                override suspend fun clear(store: UUID) {}
                override suspend fun delete(store: UUID) {}
                override suspend fun stores() = emptyList<UUID>()
            },
            iconPNG = { it }, scope = backgroundScope,
        )
        registry.refreshMetadata(registry.apps.single().id)
        val app = registry.apps.single()
        assertNull(app.shareTarget)
        assertNull(app.themeColorHex)
        assertEquals("Coach", app.name)
        assertNotNull("the page's icon", app.iconFile)
    }

    /**
     * A redirect Ovenlight doesn't follow, from https to http, comes back as the 302 itself. Its
     * page, like an error page, never names an app, colors it or gives it an icon, and neither
     * does a 302 for ovenlight.json. On a `moved` host every answer is a 302, and on `broken` all
     * but the page are a 404.
     */
    @Test
    fun testOnlyA2xxAnswerFillsInAnApp() = runTest {
        val apps = listOf("moved", "moved-connector", "broken", "notes").map { label ->
            val url = URI("https://$label.tailabc123.ts.net/")
            WebApp(name = url.host, startURL = url, discovered = label == "moved-connector")
        }
        File(dir, "apps.json").writeText(ovenlightJSON.encodeToString(ListSerializer(WebApp.serializer()), apps))
        val registry = AppRegistry(
            dir,
            session = {
                { url ->
                    val status = if (url.host.startsWith("moved")) 302 else if (url.host.startsWith("broken") && url.path != "/") 404 else 200
                    val body = when (url.path) {
                        OvenlightManifest.path -> """{"name":"Notes App","version":1,"themeColor":"#e05a00"}"""
                        "/manifest.json" -> """{"name":"Notes App","theme_color":"#e05a00"}"""
                        "/icon.png" -> "icon"
                        else -> """<title>Notes</title><link rel="manifest" href="/manifest.json"><link rel="apple-touch-icon" href="/icon.png">"""
                    }
                    FetchResponse(status, body.toByteArray())
                }
            },
            webData = object : AppRegistry.WebData {
                override fun discard(app: UUID) {}
                override suspend fun clear(store: UUID) {}
                override suspend fun delete(store: UUID) {}
                override suspend fun stores() = emptyList<UUID>()
            },
            iconPNG = { it }, scope = backgroundScope,
        )

        assertEquals("Refresh icon's haptic says which", listOf(false, false, true, true), apps.map { registry.refreshMetadata(it.id) })
        assertEquals(listOf("moved.tailabc123.ts.net", "moved-connector.tailabc123.ts.net", "Notes", "Notes App"), registry.apps.map { it.name })
        assertEquals(listOf(null, null, null, "#e05a00"), registry.apps.map { it.themeColorHex })
        assertEquals(listOf(false, false, false, true), registry.apps.map { it.iconFile != null })
    }

    /** A registry over [apps], whose computers answer [answer], with every fetch's path in [fetched]. */
    private fun answering(apps: List<WebApp>, fetched: MutableList<String>, answer: (String) -> String): AppRegistry {
        File(dir, "apps.json").writeText(ovenlightJSON.encodeToString(ListSerializer(WebApp.serializer()), apps))
        return AppRegistry(
            dir, session = { { url -> fetched += url.path; FetchResponse(200, answer(url.path).toByteArray()) } },
            webData = object : AppRegistry.WebData {
                override fun discard(app: UUID) {}
                override suspend fun clear(store: UUID) {}
                override suspend fun delete(store: UUID) {}
                override suspend fun stores() = emptyList<UUID>()
            },
            iconPNG = { it }, scope = CoroutineScope(Dispatchers.Unconfined),
        )
    }

    /**
     * A connector's word on its app stands. With no icon in its ovenlight.json the page is read
     * for one, and that's all it's read for: its own manifest's share target and color don't
     * take the connector's place.
     */
    @Test
    fun testAConnectorsShareTargetStandsOverItsPage() = runTest {
        val app = WebApp(name = "coach.tailabc123.ts.net", startURL = URI("https://coach.tailabc123.ts.net/"), discovered = true)
        val fetched = mutableListOf<String>()
        val registry = answering(listOf(app), fetched) { path ->
            when (path) {
                OvenlightManifest.path -> """{"name":"Coach","version":1,"themeColor":"#336699","shareTarget":{"action":"/share","method":"GET","enctype":"application/x-www-form-urlencoded","params":{"text":"t"}}}"""
                "/manifest.json" -> """{"theme_color":"#e05a00","icons":[{"src":"/icon.png","sizes":"512x512"}],"share_target":{"action":"/elsewhere","params":{"url":"u"}}}"""
                "/icon.png" -> "icon"
                else -> """<title>Coach</title><link rel="manifest" href="/manifest.json">"""
            }
        }
        registry.refreshMetadata(app.id)
        val refreshed = registry.apps.single()
        assertEquals(ShareTarget("/share", "GET", ShareTarget.urlencoded, ShareTarget.Params(text = "t")), refreshed.shareTarget)
        assertEquals("#336699", refreshed.themeColorHex)
        assertEquals("the page's icon", listOf(OvenlightManifest.path, "/", "/manifest.json", "/icon.png"), fetched)
        assertTrue(refreshed.iconFile != null)
    }

    /**
     * A connector that couldn't read its app's manifest leaves shareTarget out of ovenlight.json,
     * and the target saved from an earlier read stays. One that read no target says null.
     */
    @Test
    fun testAFailedShareTargetReadKeepsTheSavedTarget() = runTest {
        val saved = ShareTarget("/share", "GET", ShareTarget.urlencoded, ShareTarget.Params(text = "t"))
        val app = WebApp(name = "Coach", startURL = URI("https://coach.tailabc123.ts.net/"), discovered = true, iconFile = "coach.png", shareTarget = saved)
        var target = ""
        val registry = answering(listOf(app), mutableListOf()) { """{"name":"Coach","version":1,"icon":"/icon.png"$target}""" }
        registry.refreshMetadata(app.id)
        assertEquals(saved, registry.apps.single().shareTarget)
        val found = DiscoveredApp("coach.tailabc123.ts.net", OvenlightManifest.parse("""{"name":"Coach","version":1}""".toByteArray())!!)
        assertEquals("nor does discovery drop it", saved, DiscoveryMerge.merge(listOf(found), registry.apps, emptySet()).single().shareTarget)
        target = ""","shareTarget":null"""
        registry.refreshMetadata(app.id)
        assertNull(registry.apps.single().shareTarget)
    }

    /** A share target past 2 KB, which no app's manifest declares, isn't saved: a sharer's connector could fill the guest's apps.json with one. */
    @Test
    fun testAnOversizedShareTargetIsNotSaved() = runTest {
        val app = WebApp(name = "Coach", startURL = URI("https://coach.tailabc123.ts.net/"), discovered = true, iconFile = "coach.png")
        var action = "/share"
        val registry = answering(listOf(app), mutableListOf()) {
            """{"name":"Coach","version":1,"icon":"/icon.png","shareTarget":{"action":"$action","method":"GET","enctype":"application/x-www-form-urlencoded","params":{"text":"t"}}}"""
        }
        registry.refreshMetadata(app.id)
        assertEquals("/share", registry.apps.single().shareTarget?.action)
        action = "/" + "a".repeat(ShareTarget.maxSaved)
        registry.refreshMetadata(app.id)
        assertNull(registry.apps.single().shareTarget)
    }

    /** The picker reads each app again for its share target, and an icon the app has stays as it is, with no fetch. */
    @Test
    fun testThePickerKeepsAnIconItHas() = runTest {
        val apps = listOf(
            WebApp(name = "Coach", startURL = URI("https://coach.tailabc123.ts.net/"), discovered = true, iconFile = "coach.png"),
            WebApp(name = "Notes", startURL = URI("https://notes.tailabc123.ts.net/"), iconFile = "notes.png"),
        )
        val fetched = mutableListOf<String>()
        val registry = answering(apps, fetched) { path ->
            when (path) {
                OvenlightManifest.path -> """{"name":"Coach","version":1,"icon":"/icon.png","shareTarget":{"action":"/share","method":"GET","enctype":"application/x-www-form-urlencoded","params":{"text":"t"}}}"""
                "/manifest.json" -> """{"icons":[{"src":"/icon.png","sizes":"512x512"}],"share_target":{"action":"/share","params":{"text":"t"}}}"""
                "/icon.png" -> "icon"
                else -> """<title>Notes</title><link rel="manifest" href="/manifest.json">"""
            }
        }
        for (app in apps) registry.refreshMetadata(app.id)
        assertFalse("an icon fetched again", "/icon.png" in fetched)
        assertTrue(registry.iconRevisions.value.isEmpty())
        assertEquals(listOf("/share", "/share"), registry.apps.map { it.shareTarget?.action })

        // Refresh icon fetches it again.
        registry.refreshMetadata(apps.first().id, refetchIcon = true)
        assertEquals(1, registry.iconRevisions.value[apps.first().id])
    }
}

/** The registry's tests that need Android's own image decoding, run under Robolectric with its native graphics. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppRegistryIconTests {
    @get:Rule
    val temp = TemporaryFolder()

    private fun png(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(255, 128, 0)) }
        return ByteArrayOutputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it); it.toByteArray() }
    }

    private fun size(bitmap: Bitmap?) = bitmap?.let { listOf(it.width, it.height) }

    @Test
    fun testIconsAreDecodedSmall() {
        val png = png(2048, 1024)
        assertEquals("what a save writes", listOf(288, 144), size(IconDecoder.png(png)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }))
        assertNull("over 4096 pixels a side, refused before decoding", IconDecoder.png(png(4097, 8)))
        assertNull("over 4096 pixels high, refused too", IconDecoder.png(png(8, 4097)))

        // One an earlier build saved as the server sent it.
        val registry = offlineRegistry(temp.root)
        val app = WebApp(name = "Coach", startURL = URI("https://coach.tailabc123.ts.net/"), iconFile = "coach.png")
        File(registry.iconsDirectory, "coach.png").writeBytes(png)
        assertEquals(listOf(288, 144), size(IconDecoder.load(registry.iconFile(app))))
    }
}
