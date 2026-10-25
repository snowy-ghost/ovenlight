package com.snowyghost.ovenlight

import android.os.SystemClock
import android.view.MotionEvent
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.URI
import java.util.Collections
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The pool's tests from iOS, on a device: they need real web views. Nodes are faked. */
@RunWith(AndroidJUnit4::class)
class WebViewPoolTests {
    @get:Rule
    val composeRule = createComposeRule()

    @get:Rule
    val temp = TemporaryFolder()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scope = MainScope()
    private val clients = FakeClients()
    private lateinit var nodes: NodeManager
    private lateinit var pool: WebViewPool

    @Before
    fun setUp() {
        runBlocking { withTimeout(30_000) { WebViewSetup.state.first { it == WebViewSetup.State.Ready } } }
        onMain {
            nodes = NodeManager(
                clients, MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
                scope, Dispatchers.IO, System::currentTimeMillis, {},
            )
            pool = WebViewPool(context, nodes, scope, isLocked = MutableStateFlow(false))
        }
    }

    /** Apps with a copy (see [recipes]). */
    private val apps = mutableListOf<WebApp>()

    @After
    fun tearDown() {
        onMain {
            pool.onScreen = null
            apps.forEach { pool.discard(it.id) }
            scope.cancel()
        }
        // Their stores and copies go with them, on the main thread, where WebView answers, while this thread waits.
        apps.forEach { app -> runBlocking(Dispatchers.Main) { OvenlightApp.model.registry.remove(app.id) } }
    }

    private val funnel = WebApp(name = "Funnel", startURL = URI("https://funnel.tail0000.ts.net/"))
    private val own = WebApp(name = "Foo", startURL = URI("https://foo.taila.ts.net/"))
    private val direct = WebApp(name = "Site", startURL = URI("https://site.example.invalid/"))

    @Test
    fun testAStaleViewNeverLoadsAndIsMadeAgain() = onMain {
        val stale = pool.page(funnel)
        assertSame("before the owner's tailnet is known, a ts.net name waits on the owner's node", nodes.owner, stale.node)
        val revision = pool.revision.value
        // The owner signs in, to a tailnet this host isn't on, while the app waits.
        nodes.rememberOwnerSuffix("tailabc123.ts.net")
        assertTrue("replaced", pool.revision.value > revision)
        assertNull("nothing loaded through the owner's node", stale.view.url)
        val current = pool.page(funnel)
        assertNotSame(stale, current)
        assertNull("made again, refused", current.node)
        pool.discard(funnel.id)
    }

    @Test
    fun testLoggingOutDropsTheViewsTheOwnersNodeCarried() {
        val (ownPage, directPage, revision) = onMain {
            nodes.rememberOwnerSuffix("taila.ts.net")
            val ownPage = pool.page(own)
            assertSame(nodes.owner, ownPage.node)
            Triple(ownPage, pool.page(direct), pool.revision.value)
        }
        // On the main thread, where the pool drops views, while this thread waits.
        val loggingOut = onMain { scope.launch { nodes.owner.logOutAndForget() } }
        runBlocking { withTimeout(30_000) { loggingOut.join() } }
        onMain {
            assertTrue("an app on screen fetches a new view", pool.revision.value > revision)
            assertNotSame(ownPage, pool.page(own))
            assertSame("views on other routes stay", directPage, pool.page(direct))
            pool.discard(own.id)
            pool.discard(direct.id)
        }
    }

    @Test
    fun testANewOwnerTailnetRefusesTheOldOnesApps() = onMain {
        nodes.rememberOwnerSuffix("taila.ts.net")
        val page = pool.page(own)
        nodes.rememberOwnerSuffix("tailb.ts.net")
        assertNull("nothing carries it", nodes.node(own))
        assertTrue(MailDraft.problemReport(context, nodes, pool, own).body.contains("Connection: Refused (on no known tailnet)"))
        assertFalse("dropped at once, not at the next probe or open", pool.hasPage(own.id))
        val fresh = pool.page(own)
        assertNotSame(page, fresh)
        assertNull("another tailnet's name is refused", fresh.node)
        pool.discard(own.id)
    }

    /**
     * Recipe Box, on the owner's laptop, with a copy on the phone. Its store is listed, as the
     * launch's sweep of stores no app uses would take the copy, and the test's end removes it.
     */
    private fun recipes(): WebApp {
        val listed = onMain { OvenlightApp.model.registry.add(URI("https://laptop.tailabc123.ts.net/")) }
        return WebApp(name = "Recipe Box", startURL = listed.startURL, discovered = true, id = listed.id, dataStoreID = listed.dataStoreID).also {
            saveCopy(recipeBox, CopyStore.shared, it.dataStoreID)
            apps += it
        }
    }

    /**
     * [app]'s page through the owner's node, connected, with the laptop listed [online] and
     * answering while [reachable] says so, and the app on it while [appIsUp] does. [answers]
     * answers the page's requests ahead of its copy, as the live app does.
     */
    private fun open(
        app: WebApp, online: Boolean = true, reachable: () -> Boolean = { true }, appIsUp: () -> Boolean = { true },
        answers: AppPage.(WebResourceRequest) -> WebResourceResponse?,
    ): AppPage = onMain {
        clients.status[Membership.ownerID] = status(
            "Running", self = """"Self":{"HostName":"phone","DNSName":"phone.tailabc123.ts.net.","Online":true,"UserID":1},""",
            peers = """"k1":{"HostName":"laptop","DNSName":"laptop.tailabc123.ts.net.","Online":$online,"UserID":1}""",
        )
        clients.respond = { request ->
            when {
                !reachable() -> null
                request.url.toString() == "${app.startURL}.well-known/ovenlight.json" -> FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray())
                // A probe of the app itself, which the connector passes on to it.
                request.method == "HEAD" && request.url.toString() == app.startURL.toString() ->
                    if (appIsUp()) FetchResponse(200) else FetchResponse(502, headers = mapOf(ConnectorError.header to "unavailable"))
                else -> null
            }
        }
        nodes.rememberOwnerSuffix("tailabc123.ts.net")
        nodes.enableOwner()
        pool.page(app).apply { testAnswers = { answers(this, it) } }
    }

    private fun live() = WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), "<h1>Live</h1>".byteInputStream())

    /** The connector's answer for an app that isn't running. */
    private fun appDown() = WebResourceResponse("text/plain", "utf-8", 502, "Bad Gateway", mapOf(ConnectorError.header to "unavailable", "Cache-Control" to "no-store"), "unavailable".byteInputStream())

    /**
     * A live page back on screen checks that its computer is still there, and Ovenlight leaving
     * ends the check, which would count the time away: the return starts a new one.
     */
    @Test
    fun testALiveCheckEndsWhenOvenlightLeaves() {
        val page = open(recipes()) { live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        try {
            val (onScreen, away) = onMain {
                page.appeared()
                val onScreen = page.checksStillLive
                pool.timersPaused = true
                onScreen to page.checksStillLive
            }
            assertTrue("checks once on screen", onScreen)
            assertFalse("and stops once Ovenlight leaves", away)
        } finally {
            onMain { pool.timersPaused = false }
        }
    }

    /**
     * Closed to the launcher, with Ovenlight still in front, a live page's check ends: off screen
     * it would swap the pooled page for its copy. Opening the app again starts a new one.
     */
    @Test
    fun testALiveCheckEndsOffScreen() {
        val app = recipes()
        val page = open(app) { live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        val checks = onMain {
            pool.onScreen = app.id
            val opened = page.checksStillLive
            pool.onScreen = null
            val closed = page.checksStillLive
            pool.onScreen = app.id
            listOf(opened, closed, page.checksStillLive)
        }
        assertEquals("checks while open, not once closed, and again once reopened", listOf(true, false, true), checks)
    }

    /**
     * A copy shown because the app on its computer is down doesn't look for the computer by
     * itself, but it looks once each time it comes back on screen, as reopening the error screen
     * tried again, and goes live once the app is back.
     */
    @Test
    fun testACopyOfADownAppLooksAgainWhenReopened() {
        val app = recipes()
        val appIsUp = AtomicBoolean(false)
        val page = open(app, appIsUp = appIsUp::get) {
            when {
                copyMade.value != null -> null
                appIsUp.get() -> live()
                else -> appDown()
            }
        }
        waitFor("the copy, after the app-down tries", 30_000) { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        assertFalse(onMain { page.copyLooksForLive })
        appIsUp.set(true)
        onMain { pool.onScreen = app.id }
        waitFor("the live app") { onMain { page.copyMade.value == null && page.hasLoadedOnce.value } }
    }

    /**
     * A copy shown because the app on its computer is down stays while the app is still down:
     * its look asks the app, not only the connector, which answers for it. Back from another
     * app it doesn't look, as the app's error screen didn't. Reopened, it goes live once the
     * app answers.
     */
    @Test
    fun testADownAppsCopyStaysWhileItsAppIsDown() {
        val app = recipes()
        val appIsUp = AtomicBoolean(false)
        val liveLoads = AtomicInteger(0)
        val page = open(app, appIsUp = appIsUp::get) { request ->
            when {
                copyMade.value != null -> null
                appIsUp.get() -> live().also { if (request.isForMainFrame) liveLoads.incrementAndGet() }
                else -> appDown()
            }
        }
        waitFor("the copy, after the app-down tries", 30_000) { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        appIsUp.set(true)
        onMain { page.appeared(cameToFront = true) }
        Thread.sleep(2_000)
        assertEquals("looked back from another app", 0, liveLoads.get())
        appIsUp.set(false)
        onMain { pool.onScreen = app.id }
        // The first probe at once, and the next.
        Thread.sleep(4_000)
        assertTrue("the copy left for an app still down", onMain { page.copyMade.value != null && page.hasLoadedOnce.value })
        appIsUp.set(true)
        waitFor("the live app, as the same look finds it") { onMain { page.copyMade.value == null && page.hasLoadedOnce.value } }
        assertEquals(1, liveLoads.get())
    }

    /**
     * Android only: Try Again over a down app's copy looks on while Ovenlight is away, since
     * the app's screen stays on screen behind Recents or another app, and the app answering
     * meanwhile takes the copy live by the time Ovenlight is back. The iPhone looks again as it
     * comes back.
     */
    @Test
    fun testATryAgainLooksOnWhileOvenlightIsAway() {
        val app = recipes()
        val appIsUp = AtomicBoolean(false)
        val page = open(app, appIsUp = appIsUp::get) {
            when {
                copyMade.value != null -> null
                appIsUp.get() -> live()
                else -> appDown()
            }
        }
        onMain { pool.onScreen = app.id }
        waitFor("the copy, after the app-down tries", 30_000) { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        // As AppLifecycle leaves and comes back.
        fun away(away: Boolean) {
            nodes.pollingPaused = away
            pool.timersPaused = away
            KeepWarmSession.setAway(away)
        }
        try {
            onMain {
                page.reload()
                away(true)
            }
            // Past the look's first probe.
            Thread.sleep(2_000)
            appIsUp.set(true)
            Thread.sleep(4_000)
            onMain {
                away(false)
                pool.cameToFront()
            }
            waitFor("the live app") { onMain { page.copyMade.value == null && page.hasLoadedOnce.value } }
        } finally {
            onMain { away(false) }
        }
    }

    /**
     * Android only: a copy whose renderer goes comes back in the page that replaces its own as
     * it was, on screen or off, and after a download that was under way. One shown because the
     * app is down still doesn't look by itself, but looks as it comes on screen, and the live app
     * picks up on the page the copy replaced. The iPhone keeps the same page when its content
     * process ends.
     */
    @Test
    fun testACopyWhoseRendererGoesComesBackAsItWas() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val appIsUp = AtomicBoolean(true)
        val downLoads = AtomicInteger(0)
        val answers: AppPage.(WebResourceRequest) -> WebResourceResponse? = { request ->
            when {
                copyMade.value != null -> null
                appIsUp.get() -> live()
                else -> appDown().also { if (request.isForMainFrame) downLoads.incrementAndGet() }
            }
        }
        val first = open(app, reachable = reachable::get, appIsUp = appIsUp::get, answers = answers)
        onMain { pool.onScreen = app.id }
        waitFor("the live page") { onMain { first.hasLoadedOnce.value } }
        val soup = "${app.startURL}soup"
        onMain { first.view.loadUrl(soup) }
        waitFor("the live soup page") { onMain { first.view.url == soup && first.hasLoadedOnce.value } }
        // The computer goes, then answers with its app down: the copy that shows then doesn't look by itself.
        reachable.set(false)
        onMain { first.reload() }
        waitFor("the copy", 20_000) { onMain { first.copyMade.value != null && first.hasLoadedOnce.value } }
        appIsUp.set(false)
        reachable.set(true)
        waitFor("the down app's copy", 30_000) { onMain { first.copyMade.value != null && !first.copyLooksForLive && first.hasLoadedOnce.value } }
        val tries = downLoads.get()
        onMain { assertTrue(first.view.webViewRenderProcess!!.terminate()) }
        waitFor("the page dropped") { onMain { !pool.hasPage(app.id) } }
        // As the app's screen takes the replacement.
        val second = onMain {
            pool.onScreen = null
            pool.page(app).apply { testAnswers = { answers(this, it) } }.also { pool.onScreen = app.id }
        }
        waitFor("the copy again", 30_000) { onMain { second.copyMade.value != null && second.hasLoadedOnce.value } }
        // Past a probe, and the next.
        Thread.sleep(4_000)
        assertTrue("the copy left for an app still down", onMain { second.copyMade.value != null && !second.copyLooksForLive })
        assertEquals("tried the down app again", tries, downLoads.get())
        // Closed to the launcher with a download from the copy under way, it loses its renderer
        // too, and the app comes back meanwhile. Opened again, the next page looks.
        onMain {
            pool.onScreen = null
            second.isDownloading = true
            assertTrue(second.view.webViewRenderProcess!!.terminate())
        }
        waitFor("the renderer gone") { onMain { second.rendererGone } }
        appIsUp.set(true)
        val third = onMain { pool.page(app).apply { testAnswers = { answers(this, it) } }.also { pool.onScreen = app.id } }
        waitFor("the live app") { onMain { third.copyMade.value == null && third.hasLoadedOnce.value } }
        assertEquals("where the copy took over", soup, onMain { third.view.url })
    }

    /**
     * A copy's page that moved to a blob: document it made gives way as any copy page does,
     * under an empty page the copy answers: the first look that finds the computer goes live,
     * and nothing the document sends reaches the computer once the address is back.
     */
    @Test
    fun testABlobPageGoesBeforeItsAddress() {
        val app = recipes()
        val reachable = AtomicBoolean(false)
        val reached = Collections.synchronizedList(mutableListOf<String>())
        // Listed offline, so the copy shows at once.
        val page = open(app, online = false, reachable = reachable::get) { request ->
            when {
                copyMade.value != null -> null
                // The live page takes a moment, which the document would have to send in.
                request.isForMainFrame && request.method == "GET" -> live().also { Thread.sleep(1_000) }
                else -> live().also { reached += "${request.method} ${request.url}" }
            }
        }
        onMain { pool.onScreen = app.id }
        waitFor("the copy") { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        val document = "<h1>Report</h1><script>setInterval(() => fetch(location.origin + '/api/recipes', { method: 'POST', body: '{}' }).catch(() => {}), 50)</script>"
        onMain { page.view.evaluateJavascript("location.href = URL.createObjectURL(new Blob([${JSONObject.quote(document)}], { type: 'text/html' }))", null) }
        waitFor("the blob document") { onMain { page.view.url }?.startsWith("blob:") == true }
        Thread.sleep(500)
        reachable.set(true)
        // Try again, so the look starts now.
        onMain { page.reload() }
        waitFor("the live app at the first look", 5_000) { onMain { page.copyMade.value == null && page.hasLoadedOnce.value } }
        Thread.sleep(1_000)
        assertEquals("reached the computer", emptyList<String>(), reached.toList())
    }

    /**
     * A live page that moved to a blob: document it made goes live at its start page after its
     * copy. WebView revoked the blob as the copy replaced it, so the blob would never load again.
     */
    @Test
    fun testALivePagesOwnBlobGoesLiveAtItsStartPage() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val page = open(app, reachable = reachable::get) { if (copyMade.value != null) null else live() }
        onMain { pool.onScreen = app.id }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        onMain { page.view.evaluateJavascript("location.href = URL.createObjectURL(new Blob(['<h1>Report</h1>'], { type: 'text/html' }))", null) }
        waitFor("the blob document") { onMain { page.view.url }?.startsWith("blob:") == true }
        reachable.set(false)
        onMain { page.reload() }
        waitFor("the copy", 20_000) { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        reachable.set(true)
        onMain { page.reload() }
        waitFor("the live app") { onMain { page.copyMade.value == null && (page.hasLoadedOnce.value || page.loadError.value != null) } }
        assertNull(onMain { page.loadError.value })
        assertEquals(app.startURL.toString(), onMain { page.view.url })
    }

    /**
     * A live page whose computer goes gives way to its copy as it comes back on screen, unless
     * the person has touched it since: it stays live, and the next return checks again.
     */
    @Test
    fun testATouchedPageStaysLiveWhenItsComputerGoes() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val page = open(app, reachable = reachable::get) { if (copyMade.value != null) null else live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        reachable.set(false)
        onMain {
            page.appeared()
            val now = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val touch = MotionEvent.obtain(now, now, action, 10f, 10f, 0)
                page.view.dispatchTouchEvent(touch)
                touch.recycle()
            }
        }
        waitFor("the check's 10 seconds of probes", 20_000) { onMain { !page.checksStillLive } }
        assertNull("gave way to the copy under the person's touch", onMain { page.copyMade.value })
        onMain { page.appeared() }
        waitFor("the copy, at the next return", 20_000) { onMain { page.copyMade.value != null } }
    }

    /**
     * A live page of the app at /notes, [body], after its start page, marked kept. Its computer
     * goes while it's on screen, so it gives way to its copy, at the copy's start page. [script]
     * runs in the page on screen as the copy shows, before its page's load starts, or with
     * [started] once WebView has asked for the copy's page, which waits for it. With no
     * [script], the person taps the middle of the page then, in an activity. The page from
     * before never runs under the copy's label or at its address: the copy's page comes, or the
     * live page stays, with no copy.
     */
    private fun copysPageComes(body: String, script: String?, started: Boolean = false) {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val asked = CountDownLatch(1)
        val ran = CountDownLatch(1)
        val page = open(app, reachable = reachable::get) { request ->
            when {
                copyMade.value == null && request.url.path == "/notes" -> WebResourceResponse(
                    "text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"),
                    "<!doctype html><title>Notes</title>$body".byteInputStream(),
                )
                copyMade.value == null -> live()
                // The copy's first page waits for the script.
                request.isForMainFrame && asked.count > 0 -> {
                    asked.countDown()
                    ran.await(10, TimeUnit.SECONDS)
                    null
                }
                else -> null
            }
        }
        if (script == null) composeRule.setContent { AndroidView({ page.view }, Modifier.fillMaxSize()) }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        onMain { page.view.loadUrl("${app.startURL}notes") }
        waitFor("the live notes page") { onMain { page.hasLoadedOnce.value } && evaluate(page.view, "document.title") == "Notes" }
        evaluate(page.view, "window.kept = 'yes'")
        val ranIn = ArrayBlockingQueue<String>(1)
        val run = { page.view.evaluateJavascript("${script.orEmpty()}; String(window.kept)") { ranIn.offer(it) } }
        reachable.set(false)
        onMain {
            // At once as the copy shows, which comes just before its page's load.
            if (!started) {
                scope.launch(Dispatchers.Main.immediate) {
                    page.copyMade.first { it != null }
                    run()
                }
            }
            page.appeared()
        }
        waitFor("the copy", 20_000) { onMain { page.copyMade.value != null } }
        if (started) {
            assertTrue("WebView never asked for the copy's page", asked.await(10, TimeUnit.SECONDS))
            onMain { run() }
            if (script == null) {
                tap(
                    onMain {
                        val at = IntArray(2).also(page.view::getLocationOnScreen)
                        (at[0] + page.view.width / 2f) to (at[1] + page.view.height / 2f)
                    },
                )
                // The tap's navigation starts before the copy's page is let go.
                Thread.sleep(500)
            }
        }
        try {
            assertNotNull("the script didn't run", ranIn.poll(10, TimeUnit.SECONDS))
        } finally {
            ran.countDown()
        }
        waitFor("the copy's page, or the live page with no copy") {
            val kept = evaluate(page.view, "String(window.kept)") == "yes"
            if (onMain { page.copyMade.value } == null) kept else !kept && evaluate(page.view, "document.querySelector('h1')?.textContent") == "Recipe Box"
        }
    }

    /** A link within the page (`#top`), followed as its copy's first page is on its way. */
    @Test
    fun testTheCopysPageComesAfterAnAnchorTapAsItOpens() =
        copysPageComes("<p id='top'>Notes</p><a id='up' href='#top'>Top</a>", "document.getElementById('up').click()")

    /** As an anchor, a button made of `<a href="#">`. */
    @Test
    fun testTheCopysPageComesAfterAnEmptyHashLinkAsItOpens() =
        copysPageComes("<a id='up' href='#'>Menu</a>", "document.getElementById('up').click()")

    /** As an anchor, the page's own script setting its fragment, as a hash router does. */
    @Test
    fun testTheCopysPageComesAfterAHashChangeAsItOpens() = copysPageComes("<p>Notes</p>", "location.hash = 'x'")

    /** As a hash change as the copy opens, once WebView has asked for the copy's page. */
    @Test
    fun testTheCopysPageComesAfterAHashChangeOnceItStarted() = copysPageComes("<p>Notes</p>", "location.hash = 'x'", started = true)

    /** The page stops loading (`window.stop()`) as its copy's first page is on its way. */
    @Test
    fun testTheCopysPageComesAfterTheLivePageStopsAsItOpens() = copysPageComes("<p>Notes</p>", "window.stop()")

    /**
     * The person taps where the live page's submit was as its copy's first page is on its way.
     * Were the live page still there, the tap's navigation would take the place of the copy's,
     * and the copy would answer the form's write with a 204, which commits nothing: the live
     * page would stay at the copy's address.
     */
    @Test
    fun testTheCopysPageComesAfterAFormPostAsItOpens() = copysPageComes(
        "<form method='post' action='/notes'><button style='position:fixed;inset:0;font-size:40px'>Save</button></form>",
        script = null, started = true,
    )

    @Test
    fun testAnAppNoLongerListedGetsNoWebView() {
        val model = OvenlightApp.model
        val listed = onMain { model.registry.add(URI("https://listed.tail0000.ts.net/")) }
        val removed = WebApp(name = "Gone", startURL = URI("https://gone.tail0000.ts.net/"))
        var showing by mutableStateOf(listed)
        composeRule.setContent { OvenlightTheme { AppHostView(model, showing, onClose = {}) } }
        composeRule.waitForIdle()
        assertTrue("a listed app gets its view", onMain { model.pool.hasPage(listed.id) })
        composeRule.runOnIdle { showing = removed }
        composeRule.waitForIdle()
        assertFalse("no view, no profile, nothing routed", onMain { model.pool.hasPage(removed.id) })
        // Removing waits on WebView callbacks that come on the main thread, so it runs there
        // while this thread waits.
        val removing = onMain { model.scope.launch { model.registry.remove(listed.id) } }
        runBlocking { withTimeout(30_000) { removing.join() } }
    }
}
