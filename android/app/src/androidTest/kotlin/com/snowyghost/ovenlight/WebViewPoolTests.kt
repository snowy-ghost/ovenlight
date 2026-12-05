package com.snowyghost.ovenlight

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.HttpAuthHandler
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.core.view.doOnAttach
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewCompat
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URI
import java.time.Instant
import java.util.UUID
import java.util.Collections
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

/** How long a silent computer takes each request before the node gives up on it (see silentWhileAway). */
private const val SILENT_MILLIS = 4_000L

/** The most a node's session gives a silent computer, from first try to giving up (see restartRetrying). */
private const val NODE_LOOK_MILLIS = 8_000L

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
    private val locked = MutableStateFlow(false)

    /** How far ahead of the wall the nodes' clock runs, so a test can age what they heard. */
    private val clockAhead = AtomicLong()

    @Before
    fun setUp() {
        webViewReady()
        onMain {
            nodes = NodeManager(
                clients, MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
                scope, Dispatchers.IO, { System.currentTimeMillis() + clockAhead.get() }, {},
            )
            pool = WebViewPool(context, nodes, scope, isLocked = locked)
            // As at launch, over the test's own nodes and the registry its apps go in (see tearDown).
            pool.guests = GuestManager(nodes, OvenlightApp.model.registry, Router(), scope, SystemClock::uptimeMillis, log = {})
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

    /**
     * Android only: a view made on an app's old data store, as one asked for while Clear data
     * carried the person over, gives way to one on its new store, rather than keeping the old
     * store's sign-ins.
     */
    @Test
    fun testANewDataStoreMakesTheViewAgain() = onMain {
        val old = pool.page(direct)
        val cleared = direct.copy(dataStoreID = UUID.randomUUID())
        val current = pool.page(cleared)
        assertNotSame("the view on the old data store was kept", old, current)
        assertEquals(cleared.dataStoreID, current.app.dataStoreID)
        pool.discard(direct.id)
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

    /** Android only: a view made while the owner's node logs out, as by a tap after the first drop, doesn't outlive the logout. */
    @Test
    fun testLoggingOutDropsTheViewsMadeMeanwhile() {
        var made: AppPage? = null
        onMain {
            nodes.rememberOwnerSuffix("taila.ts.net")
            val drop = nodes.onLoggingOut
            nodes.onLoggingOut = { node ->
                drop(node)
                if (made == null) made = pool.page(own)
            }
        }
        val loggingOut = onMain { scope.launch { nodes.owner.logOutAndForget() } }
        runBlocking { withTimeout(30_000) { loggingOut.join() } }
        onMain {
            assertSame("made through the owner's node", nodes.owner, made?.node)
            assertFalse("outlived the logout", pool.hasPage(own.id))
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

    // A share

    private fun thanks() = WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), "<title>Thanks</title><h1>Thanks</h1>".byteInputStream())

    private fun shareTo(app: WebApp) = ShareRequest("${app.startURL}share?text=Soup", headers = mapOf(ShareTarget.header to "1"))

    /** A share over a live page opens at its action, and its answer ends it. */
    @Test
    fun testAShareOpensOverALivePage() {
        val app = recipes()
        val shares = CopyOnWriteArrayList<WebResourceRequest>()
        val page = open(app) { request ->
            if (request.url.path == "/share") thanks().also { shares += request } else live()
        }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        assertTrue(onMain { page.canTakeShare })
        onMain { page.share(shareTo(app)) }
        waitFor("the share's page") { evaluate(page.view, "document.title") == "Thanks" }
        assertEquals(shareTo(app).url, onMain { page.view.url })
        assertNull(onMain { page.pendingShare })
        assertNull(pool.shareFailure.value)
        assertEquals("GET", shares.single().method)
        assertEquals("1", shares.single().requestHeaders.entries.single { it.key.equals(ShareTarget.header, ignoreCase = true) }.value)
    }

    /** A share to a page the gate hasn't opened waits for the gate, and is what it loads. */
    @Test
    fun testAShareIsTheFirstPageAGateLoads() {
        val app = recipes()
        val starts = AtomicInteger()
        var waiting: ShareRequest? = null
        val page = open(app, then = {
            share(shareTo(app))
            waiting = pendingShare
        }) { request ->
            if (request.url.path == "/share") thanks() else live().also { if (request.isForMainFrame) starts.incrementAndGet() }
        }
        assertNotNull(waiting)
        waitFor("the share's page") { evaluate(page.view, "document.title") == "Thanks" }
        assertEquals(shareTo(app).url, onMain { page.view.url })
        assertEquals("the start page loaded first", 0, starts.get())
    }

    /**
     * A share waiting for its gate in a page the pool drops (a route change, a logout, a trim)
     * never goes, and the person is told nothing was sent. The app's next page has no share.
     */
    @Test
    fun testAShareInAViewThatGoesSaysNothingWasSent() {
        val app = recipes()
        val shares = AtomicInteger()
        val answer: AppPage.(WebResourceRequest) -> WebResourceResponse? = { request ->
            if (request.url.path == "/share") thanks().also { shares.incrementAndGet() } else live()
        }
        var waiting: ShareRequest? = null
        val page = open(app, then = {
            share(shareTo(app))
            waiting = pendingShare
            pool.discard(app.id)
        }, answers = answer)
        assertNotNull("waiting for the gate", waiting)
        assertNull(onMain { page.pendingShare })
        assertEquals(ShareCopy.cantReach(app), pool.shareFailure.value)
        val next = open(app, answers = answer)
        assertNotSame(page, next)
        assertNull(onMain { next.pendingShare })
        waitFor("the next page") { onMain { next.hasLoadedOnce.value } }
        assertEquals(0, shares.get())
    }

    /** A share the computer can't answer isn't tried again, and the page already on screen stays. */
    @Test
    fun testAShareThatFailsOverALivePageIsNotTriedAgain() {
        val app = recipes()
        val tries = AtomicInteger()
        val page = open(app) { request ->
            when {
                request.url.path != "/share" -> live()
                // The connector says the app is down.
                request.method == "POST" -> appDown().also { tries.incrementAndGet() }
                // The connection itself fails.
                else -> null.also { tries.incrementAndGet() }
            }
        }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        onMain { page.share(ShareRequest("${app.startURL}share", "text=Soup".toByteArray())) }
        waitFor("the share's end") { onMain { page.pendingShare == null } }
        assertEquals(ShareCopy.noAnswer(app), pool.shareFailure.value)
        waitFor("the page settled") { evaluate(page.view, "document.body.innerText")?.contains("Live") == true }
        assertEquals(app.startURL.toString(), onMain { page.view.url })
        onMain { pool.shareFailure.value = null }
        onMain { page.share(shareTo(app)) }
        waitFor("the second share's end", 20_000) { onMain { page.pendingShare == null } }
        assertEquals(ShareCopy.noAnswer(app), pool.shareFailure.value)
        assertTrue("the page's rendered state stays", onMain { page.hasLoadedOnce.value })
        Thread.sleep(2_000)
        assertEquals("tried again", 2, tries.get())
    }

    /**
     * A share whose request went may be in the app already, so the person is told to look there:
     * when no answer came, and when the connector said the app is down, which it also says when
     * the app stored the share and then dropped the connection.
     */
    @Test
    fun testAShareWithNoAnswerSaysToLookInTheApp() {
        val app = recipes()
        val shares = AtomicInteger()
        val page = open(app) { request ->
            when {
                request.url.path != "/share" -> live()
                request.method == "POST" -> appDown()
                // The answer never comes.
                else -> null.also { shares.incrementAndGet() }
            }
        }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        onMain { page.share(shareTo(app)) }
        waitFor("the share's end", 20_000) { onMain { page.pendingShare == null } }
        assertEquals(1, shares.get())
        assertEquals(ShareCopy.noAnswer(app), pool.shareFailure.value)
        onMain { pool.shareFailure.value = null }
        onMain { page.share(ShareRequest("${app.startURL}share", "text=Soup".toByteArray())) }
        waitFor("the second share's end", 20_000) { onMain { page.pendingShare == null } }
        assertEquals(ShareCopy.noAnswer(app), pool.shareFailure.value)
    }

    /** A share taken while a first page that found the app down waits to try again is what stays: the try doesn't load over it. */
    @Test
    fun testAShareDuringAnAppDownWaitIsntLoadedOver() {
        val app = recipes()
        val downLoads = AtomicInteger()
        val page = open(app) { request ->
            when {
                request.url.path == "/share" -> thanks()
                request.isForMainFrame -> appDown().also { downLoads.incrementAndGet() }
                else -> null
            }
        }
        waitFor("the app down") { downLoads.get() == 1 }
        // Inside the first wait, a second of it.
        Thread.sleep(300)
        onMain { page.share(shareTo(app)) }
        waitFor("the share's page") { evaluate(page.view, "document.title") == "Thanks" }
        Thread.sleep((AppLoadGate.appDownRetries.first().inWholeMilliseconds) * 2)
        assertEquals(shareTo(app).url, onMain { page.view.url })
        assertEquals("tried again over the share", 1, downLoads.get())
        assertNull(pool.shareFailure.value)
    }

    /**
     * A share during the load a wait for a down app ended in takes the tries left, rather than a
     * fresh set: the app's error comes after as many tries as without the share. With no copy,
     * as on iPhone: a copy would stand in for the error, and load its page through the answers.
     */
    @Test
    fun testAShareDuringAnAppDownRetryTakesOnlyTheTriesLeft() {
        val app = recipes()
        CopyStore.shared.remove(app.dataStoreID)
        val starts = AtomicInteger()
        val shares = AtomicInteger()
        val page = open(app) { request ->
            when {
                request.url.path == "/share" -> appDown().also { shares.incrementAndGet() }
                request.isForMainFrame -> {
                    starts.incrementAndGet()
                    Thread.sleep(1_000)
                    appDown()
                }
                else -> null
            }
        }
        // Inside the load the first wait ended in.
        waitFor("the app tried again", 30_000) { starts.get() == 2 }
        Thread.sleep(300)
        onMain { page.share(shareTo(app)) }
        waitFor("the app's error", 30_000) { onMain { page.loadError.value != null } }
        assertEquals("the share started the tries over", AppLoadGate.appDownRetries.size + 2, starts.get() + shares.get())
    }

    /** A first load that fails goes on as the app's own start page, with the share gone. */
    @Test
    fun testAShareThatFailsAsTheFirstPageLeavesTheAppsStart() {
        val app = recipes()
        val tries = AtomicInteger()
        val page = open(app, then = { share(shareTo(app)) }) { request ->
            if (request.url.path == "/share") null.also { tries.incrementAndGet() } else live()
        }
        waitFor("the share's end", 30_000) { onMain { page.pendingShare == null } }
        assertEquals(ShareCopy.noAnswer(app), pool.shareFailure.value)
        waitFor("the start page", 30_000) { onMain { page.hasLoadedOnce.value } && evaluate(page.view, "document.body.innerText")?.contains("Live") == true }
        assertFalse("Back goes to the share", onMain { page.view.canGoBack() })
        assertEquals(1, tries.get())
    }

    /**
     * The connector's 502 as the script reads it, with no header: WebView may finish the page before it
     * reports the error, so this is that order, every time.
     */
    private fun downToTheScriptOnly() = WebResourceResponse("text/plain", "utf-8", 502, "Bad Gateway", mapOf("Cache-Control" to "no-store"), "not running".byteInputStream())

    /** The page finished before the error said why: still no share, and the page on screen comes back. */
    @Test
    fun testAShareFinishingAsTheAppDownComesBackOverALivePage() {
        val app = recipes()
        val tries = AtomicInteger()
        val page = open(app) { request ->
            if (request.url.path == "/share") downToTheScriptOnly().also { tries.incrementAndGet() } else live()
        }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        for (share in listOf(shareTo(app), ShareRequest("${app.startURL}share", "text=Soup".toByteArray()))) {
            onMain { pool.shareFailure.value = null }
            onMain { page.share(share) }
            waitFor("the alert", 20_000) { onMain { pool.shareFailure.value } == ShareCopy.noAnswer(app) }
            assertNull(onMain { page.pendingShare })
            waitFor("the page back", 20_000) {
                evaluate(page.view, "document.body.innerText")?.contains("Live") == true && onMain { page.view.url } == app.startURL.toString()
            }
        }
        Thread.sleep(2_000)
        assertEquals("tried again", 2, tries.get())
    }

    /** As the first page, it says so, and goes on to the start page with no way Back to the share. */
    @Test
    fun testAShareFinishingAsTheAppDownSaysSoAsTheFirstPage() {
        val app = recipes()
        val tries = AtomicInteger()
        val page = open(app, then = { share(shareTo(app)) }) { request ->
            if (request.url.path == "/share") downToTheScriptOnly().also { tries.incrementAndGet() } else live()
        }
        waitFor("the alert", 30_000) { onMain { pool.shareFailure.value } == ShareCopy.noAnswer(app) }
        waitFor("the start page", 30_000) { onMain { page.hasLoadedOnce.value } && evaluate(page.view, "document.body.innerText")?.contains("Live") == true }
        assertFalse("Back goes to the share", onMain { page.view.canGoBack() })
        assertEquals(1, tries.get())
    }

    /** A page finishing while a later share waits for the gate is no answer to it, so the share still goes. */
    @Test
    fun testALaterShareIsntClearedByAnEarlierPageFinishing() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val shares = CopyOnWriteArrayList<String>()
        val page = open(app, reachable = reachable::get) { request ->
            when (request.url.path) {
                "/share" -> thanks().also { shares += request.url.query.orEmpty() }
                "/slow" -> WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), "<h1>Live</h1><img src='/held'>".byteInputStream())
                "/held" -> {
                    asked.countDown()
                    answer.await(30, TimeUnit.SECONDS)
                    null
                }
                else -> live()
            }
        }
        try {
            waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
            onMain { page.share(shareTo(app)) }
            waitFor("the first share's page") { evaluate(page.view, "document.title") == "Thanks" && onMain { page.pendingShare == null } }
            onMain { page.open("${app.startURL}slow", "n1") }
            assertTrue(asked.await(20, TimeUnit.SECONDS))
            reachable.set(false)
            val later = ShareRequest("${app.startURL}share?text=Stew", headers = mapOf(ShareTarget.header to "1"))
            onMain {
                page.reload()
                page.share(later)
                assertSame(later, page.pendingShare)
            }
            answer.countDown()
            waitFor("the slow page finishing") { onMain { page.view.progress } == 100 }
            Thread.sleep(500)
            reachable.set(true)
            waitFor("the later share", 20_000) { shares.size == 2 }
            assertEquals("text=Stew", shares.last())
            assertNull(pool.shareFailure.value)
        } finally {
            answer.countDown()
        }
    }

    /** Nor is a page's look that answers late: a later share on its way still says so when it fails. */
    @Test
    fun testALaterShareIsntClearedByAnEarlierPagesLateLook() {
        val app = recipes()
        val answer = CountDownLatch(1)
        val later = CountDownLatch(1)
        // Holds up the page's script past the look onPageFinished asks for.
        val busy = "<title>Busy</title><h1>Busy</h1><script>addEventListener('load', () => setTimeout(() => { const end = Date.now() + 2000; while (Date.now() < end); }))</script>"
        val page = open(app) { request ->
            when {
                request.url.path == "/busy" -> WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), busy.byteInputStream())
                request.url.query == "text=Stew" -> {
                    later.countDown()
                    answer.await(30, TimeUnit.SECONDS)
                    null
                }
                request.url.path == "/share" -> thanks()
                else -> live()
            }
        }
        try {
            waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
            onMain { page.share(shareTo(app)) }
            waitFor("the first share's page") { evaluate(page.view, "document.title") == "Thanks" && onMain { page.pendingShare == null } }
            onMain { page.open("${app.startURL}busy", "n1") }
            waitFor("the busy page finishing") { onMain { page.view.url == "${app.startURL}busy" && page.view.progress == 100 } }
            onMain { page.share(ShareRequest("${app.startURL}share?text=Stew", headers = mapOf(ShareTarget.header to "1"))) }
            assertTrue(later.await(20, TimeUnit.SECONDS))
            // Past the script, and the look.
            Thread.sleep(3_000)
            assertNotNull("cleared on its way", onMain { page.pendingShare })
            answer.countDown()
            waitFor("the alert", 20_000) { onMain { pool.shareFailure.value } == ShareCopy.noAnswer(app) }
        } finally {
            answer.countDown()
        }
    }

    private fun noContent() = WebResourceResponse("text/plain", "utf-8", 204, "No Content", mapOf("Cache-Control" to "no-store"), "".byteInputStream())

    /** A 204 commits no page, and the app has the words: nothing later calls that share failed. */
    @Test
    fun testAShareTheAppAnswersWithNoContentIsntCalledFailed() {
        val app = recipes()
        val shares = AtomicInteger()
        val gone = AtomicInteger()
        val page = open(app) { request ->
            when (request.url.path) {
                "/share" -> noContent().also { shares.incrementAndGet() }
                "/gone" -> null.also { gone.incrementAndGet() }
                else -> live()
            }
        }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        onMain { page.share(shareTo(app)) }
        waitFor("the share's end") { onMain { page.pendingShare == null } }
        assertEquals(app.startURL.toString(), onMain { page.view.url })
        // A load of the page's own fails, with no share to answer for.
        evaluate(page.view, "location.href = '/gone'")
        waitFor("the failed load") { gone.get() == 1 }
        Thread.sleep(1_000)
        assertNull(pool.shareFailure.value)
        assertEquals("sent again", 1, shares.get())
    }

    /**
     * A navigation that leaves the page's document in place (a route change, a 204, an
     * attachment) never reaches onPageStarted, so the page keeps its microphone's grant and stop,
     * and the lock still ends the recording.
     */
    @Test
    fun testTheLockEndsTheMicrophoneAfterNavigationsThatNeverCommit() {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        val app = recipes()
        val asked = ConcurrentHashMap.newKeySet<String>()
        val page = open(app) { request ->
            asked += request.url.path.orEmpty()
            when (request.url.path) {
                "/204" -> noContent()
                "/file" -> WebResourceResponse("text/csv", "utf-8", 200, "OK", mapOf("Content-Disposition" to "attachment; filename=a.csv", "Cache-Control" to "no-store"), "a,b\n".byteInputStream())
                else -> live()
            }
        }
        var activity: Context? = null
        composeRule.setContent {
            activity = LocalContext.current
            AndroidView({ page.view }, Modifier.fillMaxSize())
        }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        onMain {
            page.attach(activity!!)
            pool.onScreen = app.id
            pool.stopCaptureWhenLocked()
        }
        // The owner's own app: the microphone without Ovenlight's question.
        evaluate(page.view, "window.loadedAt = String(Math.random()); navigator.mediaDevices.getUserMedia({ audio: true }).then(s => { window.track = s.getAudioTracks()[0]; }, e => { window.failed = e.name; }); 'asked'")
        waitFor("the microphone") { evaluate(page.view, "window.track ? window.track.readyState : String(window.failed)") == "live" }
        waitFor("Ovenlight recording") { CaptureMonitor.capturing(context, camera = false) }
        val loaded = evaluate(page.view, "window.loadedAt")
        evaluate(page.view, "history.pushState({}, '', '/route'); 'moved'")
        evaluate(page.view, "location.href = '/204'; 'went'")
        waitFor("the 204") { "/204" in asked }
        evaluate(page.view, "location.href = '/file'; 'went'")
        waitFor("the attachment") { "/file" in asked }
        Thread.sleep(1_000)
        assertEquals("the same document", loaded, evaluate(page.view, "window.loadedAt"))
        assertEquals("its microphone runs on", "live", evaluate(page.view, "window.track.readyState"))
        onMain { locked.value = true }
        Thread.sleep(3_000)
        assertFalse("Ovenlight still records 3 seconds after the lock", CaptureMonitor.capturing(context, camera = false))
        assertEquals("the lock's stop reached the page script", "ended", evaluate(page.view, "window.track.readyState"))
    }

    /**
     * A page the pool drops for a new view (its route changed, its renderer went) stops its
     * microphone as it goes, as the lock does: destroying its view ends the recording.
     */
    @Test
    fun testReplacingAPageStopsItsCapture() {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        val app = recipes()
        val page = open(app) { live() }
        var activity: Context? = null
        composeRule.setContent {
            activity = LocalContext.current
            AndroidView({ page.view }, Modifier.fillMaxSize())
        }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        onMain {
            page.attach(activity!!)
            pool.onScreen = app.id
        }
        // The owner's own app: the microphone without Ovenlight's question.
        evaluate(page.view, "navigator.mediaDevices.getUserMedia({ audio: true }).then(s => { window.track = s.getAudioTracks()[0]; }, e => { window.failed = e.name; }); 'asked'")
        waitFor("the microphone") { evaluate(page.view, "window.track ? window.track.readyState : String(window.failed)") == "live" }
        waitFor("Ovenlight recording") { CaptureMonitor.capturing(context, camera = false) }
        onMain { pool.replace(page) }
        waitFor("the dropped page's recording to end", 3_000) { !CaptureMonitor.capturing(context, camera = false) }
    }

    /** As the first page, a 204 leaves nothing on screen, so the app's start page comes. */
    @Test
    fun testAShareTheAppAnswersWithNoContentAsTheFirstPageLeavesTheAppsStart() {
        val app = recipes()
        val shares = AtomicInteger()
        val page = open(app, then = { share(shareTo(app)) }) { request ->
            if (request.url.path == "/share") noContent().also { shares.incrementAndGet() } else live()
        }
        waitFor("the start page", 30_000) { onMain { page.hasLoadedOnce.value } && evaluate(page.view, "document.body.innerText")?.contains("Live") == true }
        assertNull(onMain { page.pendingShare })
        assertNull(pool.shareFailure.value)
        assertFalse("Back goes to the share", onMain { page.view.canGoBack() })
        assertEquals(1, shares.get())
    }

    /**
     * The start page that comes after a share's 204 is no answer to the share: one that answers
     * 204 too is asked for once, not again without end.
     */
    @Test
    fun testAShareAnsweredWithNoContentLoadsTheStartPageOnce() {
        val app = recipes()
        val starts = AtomicInteger()
        val shares = AtomicInteger()
        open(app, then = { share(shareTo(app)) }) { request ->
            noContent().also {
                when (request.url.path) {
                    "/share" -> shares.incrementAndGet()
                    "/" -> starts.incrementAndGet()
                }
            }
        }
        waitFor("the app's start page", 30_000) { starts.get() >= 1 }
        Thread.sleep(2_000)
        assertEquals("the start page loaded again", 1, starts.get())
        assertEquals(1, shares.get())
    }

    /** A share dropped for another to the same address still finishes, and that's no answer to the second. */
    @Test
    fun testASecondShareIsntClearedByTheOneItDropped() {
        val app = recipes()
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val posts = AtomicInteger()
        val page = open(app) { request ->
            if (request.url.path == "/share") {
                if (posts.incrementAndGet() == 1) first.countDown() else second.countDown()
                answer.await(30, TimeUnit.SECONDS)
                null
            } else {
                live()
            }
        }
        try {
            waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
            onMain { page.share(ShareRequest("${app.startURL}share", "text=Soup".toByteArray())) }
            assertTrue(first.await(20, TimeUnit.SECONDS))
            onMain { page.share(ShareRequest("${app.startURL}share", "text=Stew".toByteArray())) }
            assertTrue(second.await(20, TimeUnit.SECONDS))
            Thread.sleep(2_000)
            assertNotNull("cleared on its way", onMain { page.pendingShare })
            answer.countDown()
            waitFor("the alert", 20_000) { onMain { pool.shareFailure.value } == ShareCopy.noAnswer(app) }
        } finally {
            answer.countDown()
        }
    }

    /** A share that failed is never sent later: not to the copy, and not when the live app picks up after it. */
    @Test
    fun testAFailedShareNeverComesBackWithACopy() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val tries = AtomicInteger()
        val page = open(app, reachable = reachable::get, then = { share(shareTo(app)) }) { request ->
            when {
                request.url.path == "/share" -> if (tries.incrementAndGet() == 1) null.also { reachable.set(false) } else thanks()
                copyMade.value == null -> live()
                else -> null
            }
        }
        waitFor("the copy", 60_000) { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        assertEquals(ShareCopy.noAnswer(app), pool.shareFailure.value)
        assertFalse("the copy has the words", onMain { page.view.url }!!.contains("Soup"))
        reachable.set(true)
        onMain { pool.onScreen = app.id }
        waitFor("the live app", 60_000) { onMain { page.copyMade.value == null && page.hasLoadedOnce.value } }
        Thread.sleep(1_000)
        assertEquals("sent again", 1, tries.get())
        assertEquals("Live", evaluate(page.view, "document.body.innerText")?.trim('"'))
    }

    /** A share goes to the computer that just answered, past a copy the page before it handed on. */
    @Test
    fun testAShareGoesPastACopyHandedOn() {
        val app = recipes()
        val answers: AppPage.(WebResourceRequest) -> WebResourceResponse? = { request -> if (request.url.path == "/share") thanks() else live() }
        val first = open(app, answers = answers)
        waitFor("the live page") { onMain { first.hasLoadedOnce.value } }
        val new = onMain {
            pool.replace(first, AppPage.ShownCopy(looksForLive = true, returnTo = null, seen = true))
            pool.share(shareTo(app), app)
            pool.page(app).also { it.testAnswers = { request -> answers(it, request) } }
        }
        waitFor("the share's page", 30_000) { evaluate(new.view, "document.title") == "Thanks" }
        assertNull(pool.shareFailure.value)
    }

    /** A share never lands in a copy on screen: it goes no further, and the copy's page stays. */
    @Test
    fun testAShareNeverLoadsInACopyOnScreen() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val tries = AtomicInteger()
        val page = open(app, reachable = reachable::get) { request ->
            if (request.url.path == "/share") thanks().also { tries.incrementAndGet() } else if (copyMade.value == null) live() else null
        }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        reachable.set(false)
        onMain { page.reload() }
        waitFor("the copy", 30_000) { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        val before = onMain { page.view.url }
        assertFalse(onMain { page.canTakeShare })
        onMain { page.share(shareTo(app)) }
        assertNull(onMain { page.pendingShare })
        assertEquals(ShareCopy.cantReach(app), pool.shareFailure.value)
        Thread.sleep(1_000)
        assertEquals(before, onMain { page.view.url })
        assertEquals(0, tries.get())
    }

    /** The pool's view on a copy gives way to a new one, so the share's own gate decides. */
    @Test
    fun testTheComputerAnsweringAShareReplacesAViewOnItsCopy() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val answers: AppPage.(WebResourceRequest) -> WebResourceResponse? = { request ->
            when {
                request.url.path == "/share" -> thanks()
                copyMade.value == null -> live()
                else -> null
            }
        }
        val first = open(app, reachable = reachable::get, answers = answers)
        waitFor("the live page") { onMain { first.hasLoadedOnce.value } }
        reachable.set(false)
        onMain { first.reload() }
        waitFor("the copy", 30_000) { onMain { first.copyMade.value != null && first.hasLoadedOnce.value } }
        reachable.set(true)
        val new = onMain {
            pool.share(shareTo(app), app)
            pool.page(app).also {
                it.testAnswers = { request -> answers(it, request) }
                assertNotNull(it.pendingShare)
            }
        }
        assertNotSame("a share waited in a view on its copy", first, new)
        waitFor("the share's page", 30_000) { evaluate(new.view, "document.title") == "Thanks" }
    }

    /** The gate giving way to the copy takes the share with it, before the copy can open, so the copy never sees it. */
    @Test
    fun testAShareGoesBeforeACopyOpens() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val tries = AtomicInteger()
        val page = open(app, reachable = reachable::get) { request ->
            if (request.url.path == "/share") thanks().also { tries.incrementAndGet() } else if (copyMade.value == null) live() else null
        }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        reachable.set(false)
        val waiting = onMain {
            page.reload()
            page.share(shareTo(app))
            page.pendingShare
        }
        assertNotNull(waiting)
        waitFor("the copy", 30_000) { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        assertNull("the share outlived the gate", onMain { page.pendingShare })
        assertEquals(ShareCopy.cantReach(app), pool.shareFailure.value)
        assertFalse("the copy got the share", onMain { page.view.url }!!.contains("Soup"))
        assertEquals(0, tries.get())
    }

    /** A page whose renderer ended while away goes as the share comes, and the share starts in the new one. */
    @Test
    fun testAShareReachesAPageWhoseProcessEndedWhileAway() {
        val app = recipes()
        val answers: AppPage.(WebResourceRequest) -> WebResourceResponse? = { request -> if (request.url.path == "/share") thanks() else live() }
        val first = open(app, answers = answers)
        waitFor("the live page") { onMain { first.hasLoadedOnce.value } }
        onMain { assertTrue(first.view.webViewRenderProcess!!.terminate()) }
        waitFor("the page dropped") { onMain { !pool.hasPage(app.id) } }
        val new = onMain {
            pool.share(shareTo(app), app)
            pool.page(app).also { it.testAnswers = { request -> answers(it, request) } }
        }
        waitFor("the share's page") { evaluate(new.view, "document.title") == "Thanks" }
        assertNull(onMain { new.pendingShare })
        assertNull(pool.shareFailure.value)
    }

    /** Reload, or Try Again, while a share is on its way loads the page, not the share again: the app may already have it. */
    @Test
    fun testAReloadWhileAShareIsOnItsWayDoesntSendItTwice() {
        val app = recipes()
        val posts = AtomicInteger()
        val answer = CountDownLatch(1)
        val page = open(app) { request ->
            if (request.url.path == "/share") {
                posts.incrementAndGet()
                answer.await(30, TimeUnit.SECONDS)
                thanks()
            } else {
                live()
            }
        }
        try {
            waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
            onMain { page.share(ShareRequest("${app.startURL}share", "text=Soup".toByteArray())) }
            waitFor("the share on its way") { posts.get() == 1 }
            onMain { page.reload() }
            // Time for a probe and a load.
            Thread.sleep(3_000)
            assertEquals("the share went twice", 1, posts.get())
            assertNull(onMain { page.pendingShare })
            assertNull(pool.shareFailure.value)
            assertEquals(app.startURL.toString(), onMain { page.view.url })
        } finally {
            answer.countDown()
        }
    }

    /** Reload once a share has landed on its own address loads the app's start page, never the share again. */
    @Test
    fun testAReloadOfAShareLoadsTheStartPage() {
        val app = recipes()
        val shares = AtomicInteger()
        val page = open(app) { request ->
            if (request.url.path == "/share") thanks().also { shares.incrementAndGet() } else live()
        }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        onMain { page.share(ShareRequest("${app.startURL}share", "text=Soup".toByteArray())) }
        waitFor("the share's page") { evaluate(page.view, "document.title") == "Thanks" }
        onMain { page.reload() }
        waitFor("the start page") { onMain { page.view.url } == app.startURL.toString() && evaluate(page.view, "document.body.innerText")?.contains("Live") == true }
        assertEquals("the share went twice", 1, shares.get())
    }

    /**
     * Reload loads the start page over the history entry a share landed on, and loads again a
     * page the person went to since, though it has the address a share went to.
     */
    @Test
    fun testReloadLoadsAgainALaterPageAtTheSharesAddress() {
        val app = recipes()
        val loads = ConcurrentHashMap<String, Int>()
        val page = open(app) { request ->
            if (request.isForMainFrame) loads.merge(request.url.path.orEmpty(), 1, Int::plus)
            if (request.url.path == "/share") thanks() else live()
        }
        fun loaded(path: String) = loads[path] ?: 0
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        onMain { page.share(shareTo(app)) }
        waitFor("the share's page") { evaluate(page.view, "document.title") == "Thanks" && onMain { page.pendingShare } == null }
        onMain { page.reload() }
        waitFor("the start page") { onMain { page.view.url } == app.startURL.toString() && loaded("/") == 2 }
        assertEquals("the share went twice", 1, loaded("/share"))

        onMain { page.share(shareTo(app)) }
        waitFor("the second share's page") { loaded("/share") == 2 && evaluate(page.view, "document.title") == "Thanks" && onMain { page.pendingShare } == null }
        evaluate(page.view, "location.href = '/thanks'; 1")
        waitFor("a page after it") { loaded("/thanks") == 1 && onMain { page.view.url }?.endsWith("/thanks") == true }
        evaluate(page.view, "location.href = '/share?text=Soup'; 1")
        waitFor("a later page at the share's address") { loaded("/share") == 3 && evaluate(page.view, "document.title") == "Thanks" }
        onMain { page.reload() }
        waitFor("that page again") { loaded("/share") == 4 }
        assertEquals("Reload loaded the start page", 2, loaded("/"))
        assertEquals("${app.startURL}share?text=Soup", onMain { page.view.url })
    }

    /**
     * WebView carries the mark of a GET share across a redirect, so the connector leaves the
     * page it lands on out of a copy too. postUrl takes no headers: a POST's mark never goes,
     * and the page its redirect lands on is an ordinary GET. A test server, since a page's
     * answers here can't be a redirect.
     */
    @Test
    fun testAShareKeepsItsMarkAcrossARedirect() {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val marks = ConcurrentHashMap<String, String>()
        thread(isDaemon = true) {
            runCatching {
                while (true) server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    val first = reader.readLine().orEmpty().split(" ")
                    val lines = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.toList()
                    val path = URI(first[1]).path
                    marks["${first[0]} $path"] = lines.firstOrNull { it.startsWith("${ShareTarget.header}:", ignoreCase = true) }?.substringAfter(':')?.trim() ?: "none"
                    val length = lines.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                    repeat(length) { reader.read() }
                    val answer = when (path) {
                        "/share" -> "HTTP/1.1 303 See Other\r\nLocation: /thanks\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        else -> "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    }
                    socket.getOutputStream().write(answer.toByteArray())
                }
            }
        }
        // Every view goes through the proxy, so the test server plays it.
        useProxy("http://127.0.0.1:${server.localPort}")
        val view = onMain { WebView(context).apply { webViewClient = TestWebViewClient() } }
        try {
            val page = "http://localhost:${server.localPort}/share"
            onMain { view.loadUrl("$page?text=Soup", mapOf(ShareTarget.header to "1")) }
            waitFor("the GET's redirect") { marks.containsKey("GET /thanks") }
            assertEquals("1", marks["GET /share"])
            assertEquals("the redirect's target didn't carry the mark", "1", marks["GET /thanks"])
            marks.clear()
            onMain { view.postUrl(page, "text=Soup".toByteArray()) }
            waitFor("the POST's redirect") { marks.containsKey("GET /thanks") }
            assertEquals("none", marks["POST /share"])
            assertEquals("none", marks["GET /thanks"])
        } finally {
            onMain { view.destroy() }
            useProxy("http://${TailnetCore.proxyAddress}")
            server.close()
        }
    }

    /**
     * Android only: what WebView reports of a redirected load, which [AppPage.loadedByGet] reads
     * to know that a page lost to a failed load goes back to the page a redirect led to. Asked
     * for by GET, that page counts, and after a form's POST it doesn't. A test server through the
     * proxy, as above, since an app's own page would need its computer's certificate.
     */
    @Test
    fun testARedirectedGetIsAPageToGoBackTo() {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            runCatching {
                while (true) server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    val path = URI(reader.readLine().orEmpty().split(" ")[1]).path
                    val lines = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.toList()
                    val length = lines.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                    repeat(length) { reader.read() }
                    val answer = when (path) {
                        "/old" -> "HTTP/1.1 303 See Other\r\nLocation: /notes\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        else -> "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nCache-Control: no-store\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    }
                    socket.getOutputStream().write(answer.toByteArray())
                }
            }
        }
        useProxy("http://127.0.0.1:${server.localPort}")
        // What AppPage's client keeps of each load.
        val request = AtomicReference<Pair<String, String>?>()
        val finished = CopyOnWriteArrayList<Pair<String, String?>>()
        val view = onMain {
            WebView(context).apply {
                webViewClient = object : TestWebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, asked: WebResourceRequest): WebResourceResponse? {
                        if (asked.isForMainFrame) request.set(AppPage.withoutFragment(asked.url.toString()) to asked.method)
                        return null
                    }

                    override fun onPageFinished(view: WebView, url: String) {
                        finished += url to view.copyBackForwardList().currentItem?.takeIf { it.url == url }?.originalUrl
                    }
                }
            }
        }
        try {
            val old = "http://localhost:${server.localPort}/old"
            val notes = "http://localhost:${server.localPort}/notes"
            onMain { view.loadUrl(old) }
            waitFor("the GET's redirect") { finished.isNotEmpty() }
            val (url, originalUrl) = finished.single()
            assertEquals(notes, url)
            assertEquals(old, originalUrl)
            assertTrue("a GET's redirect didn't count", AppPage.loadedByGet(request.get(), url, originalUrl, null))
            finished.clear()
            onMain { view.postUrl(old, "text=Soup".toByteArray()) }
            waitFor("the POST's redirect") { finished.isNotEmpty() }
            val (postedTo, postedFrom) = finished.single()
            assertEquals(notes, postedTo)
            assertFalse("a POST's redirect counted", AppPage.loadedByGet(request.get(), postedTo, postedFrom, null))
        } finally {
            onMain { view.destroy() }
            useProxy("http://${TailnetCore.proxyAddress}")
            server.close()
        }
    }

    // A tapped page's node.

    /**
     * A plain HTTP server on loopback, for WebView's own part through the proxy as above: each
     * path's status line's end and headers, else an uncached 200, with its body if it has one
     * (JavaScript for a .js path, else HTML), and each GET's path with the node it named.
     */
    private class NodeServer(private val heads: Map<String, String>, private val bodies: Map<String, String> = emptyMap()) : AutoCloseable {
        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val asked = CopyOnWriteArrayList<Pair<String, String?>>()
        val port get() = socket.localPort

        init {
            thread(isDaemon = true) {
                runCatching {
                    while (true) socket.accept().use { client ->
                        val reader = client.getInputStream().bufferedReader()
                        val path = URI(reader.readLine().orEmpty().split(" ")[1]).path
                        val lines = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.toList()
                        asked += path to lines.firstOrNull { it.startsWith("${AppPage.NODE_HEADER}:", ignoreCase = true) }?.substringAfter(':')?.trim()
                        val head = heads[path] ?: "200 OK\r\nCache-Control: no-store"
                        val body = bodies[path].orEmpty().toByteArray()
                        val type = if (path.endsWith(".js")) "text/javascript" else "text/html"
                        client.getOutputStream().write("HTTP/1.1 $head\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray() + body)
                    }
                }
            }
        }

        fun url(path: String) = "http://localhost:$port$path"
        fun gets(path: String) = asked.count { it.first == path }
        fun node(path: String) = asked.lastOrNull { it.first == path }?.second
        override fun close() = socket.close()
    }

    /** A bare view, in [profile] if one is named, and the pages it finished. */
    private fun bareView(profile: String? = null): Pair<WebView, CopyOnWriteArrayList<String>> {
        val finished = CopyOnWriteArrayList<String>()
        val view = onMain {
            WebView(context).apply {
                profile?.let { WebViewCompat.setProfile(this, it) }
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                webViewClient = object : TestWebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        finished += url
                    }
                }
            }
        }
        return view to finished
    }

    private fun load(view: WebView, finished: List<String>, url: String, headers: Map<String, String> = emptyMap()) {
        val before = finished.size
        onMain { view.loadUrl(url, headers) }
        waitFor(url) { finished.size > before }
    }

    /**
     * A tapped notification's page loads from the app node its message was posted for, named in
     * Ovenlight-Node, and never from WebView's cache, where another node's page could wait; once
     * it loaded, loads go as ever. WebView's own part through a test server: its cache serves a
     * plain load, and the tap's LOAD_NO_CACHE skips it.
     */
    @Test
    fun testATapLoadsItsPageFromItsNodeAndNeverFromTheCache() {
        val app = recipes()
        val asked = CopyOnWriteArrayList<String?>()
        val page = open(app) { request ->
            if (request.url.path == "/today") asked += request.requestHeaders.entries.firstOrNull { it.key.equals(AppPage.NODE_HEADER, ignoreCase = true) }?.value
            live()
        }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        val skipping = onMain {
            page.open("${app.startURL}today", "n1")
            page.view.settings.cacheMode
        }
        assertEquals(WebSettings.LOAD_NO_CACHE, skipping)
        waitFor("the tapped page") { onMain { page.view.url == "${app.startURL}today" && page.view.progress == 100 } }
        assertEquals(listOf("n1"), asked)
        assertEquals("as ever once it loaded", WebSettings.LOAD_DEFAULT, onMain { page.view.settings.cacheMode })
        NodeServer(mapOf("/today" to "200 OK\r\nCache-Control: max-age=600")).use { server ->
            useProxy("http://127.0.0.1:${server.port}")
            val (view, finished) = bareView()
            try {
                for (path in listOf("/today", "/", "/today", "/")) load(view, finished, server.url(path))
                assertEquals("a plain load comes from the cache", 1, server.gets("/today"))
                onMain { view.settings.cacheMode = WebSettings.LOAD_NO_CACHE }
                load(view, finished, server.url("/today"), mapOf(AppPage.NODE_HEADER to "n1"))
                assertEquals("the tap loaded from the cache", 2, server.gets("/today"))
                assertEquals("n1", server.node("/today"))
            } finally {
                onMain { view.destroy() }
                useProxy("http://${TailnetCore.proxyAddress}")
            }
        }
    }

    /**
     * The loads whose answer names the node to onReceivedHttpError, which AppPage counts an
     * other_node on (namedNode): a load with the header, its reload and its same-origin
     * redirect, never a page's own location change. WebView's own part, through a test server
     * on the network path, since a page's answers come from shouldInterceptRequest.
     */
    @Test
    fun testOnlyALoadThatNamedTheNodeNamesItToItsAnswer() {
        val otherNode = "409 Conflict\r\n${ConnectorError.header}: ${ConnectorError.OtherNode.code}\r\nCache-Control: no-store"
        NodeServer(mapOf("/today" to otherNode, "/hop" to "302 Found\r\nLocation: /today")).use { server ->
            useProxy("http://127.0.0.1:${server.port}")
            val finished = CopyOnWriteArrayList<String>()
            val answered = CopyOnWriteArrayList<String?>()
            val view = onMain {
                WebView(context).apply {
                    settings.javaScriptEnabled = true
                    webViewClient = object : TestWebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            finished += url
                        }

                        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                            if (request.isForMainFrame) answered += request.requestHeaders.entries.firstOrNull { it.key.equals(AppPage.NODE_HEADER, ignoreCase = true) }?.value
                        }
                    }
                }
            }
            try {
                val named = mapOf(AppPage.NODE_HEADER to "n1")
                load(view, finished, server.url("/today"), named)
                waitFor("the tap's answer") { answered.size == 1 }
                onMain { view.reload() }
                waitFor("the reload's answer") { answered.size == 2 }
                load(view, finished, server.url("/hop"), named)
                waitFor("the redirect's answer") { answered.size == 3 }
                assertEquals("n1", server.node("/today"))
                load(view, finished, server.url("/"))
                evaluate(view, "location.href = '/today'; 1")
                waitFor("the page's own load's answer") { answered.size == 4 }
                assertEquals(listOf("n1", "n1", "n1", null), answered.toList())
            } finally {
                onMain { view.destroy() }
                useProxy("http://${TailnetCore.proxyAddress}")
            }
        }
    }

    /**
     * A tapped page's redirect, on its own origin, names the node too: WebView keeps the header.
     * WebView's own part alone, through a test server, since a page's answers come from
     * shouldInterceptRequest, which can't redirect.
     */
    @Test
    fun testATapsRedirectKeepsItsNode() {
        NodeServer(mapOf("/hop" to "303 See Other\r\nLocation: /next")).use { server ->
            useProxy("http://127.0.0.1:${server.port}")
            val (view, finished) = bareView()
            try {
                onMain { view.settings.cacheMode = WebSettings.LOAD_NO_CACHE }
                load(view, finished, server.url("/hop"), mapOf(AppPage.NODE_HEADER to "n1"))
                assertEquals("n1", server.node("/hop"))
                assertEquals(1, server.gets("/next"))
                assertEquals("the redirect went without it", "n1", server.node("/next"))
            } finally {
                onMain { view.destroy() }
                useProxy("http://${TailnetCore.proxyAddress}")
            }
        }
    }

    /** Every load of a tapped page names its node until one loads: the tries again of an app that's down, and Try Again after them. */
    @Test
    fun testATapsRetryAndReloadKeepItsNode() {
        val app = WebApp(name = "Recipe Box", startURL = URI("https://laptop.tailabc123.ts.net/"))
        val asked = CopyOnWriteArrayList<String?>()
        // As the first load.
        val page = open(app, then = { this.open("${app.startURL}today", "n1") }) { request ->
            if (request.url.path != "/today") return@open live()
            asked += request.requestHeaders.entries.firstOrNull { it.key.equals(AppPage.NODE_HEADER, ignoreCase = true) }?.value
            appDown()
        }
        waitFor("the error", 30_000) { onMain { page.loadError.value != null } }
        val tries = AppLoadGate.appDownRetries.size + 1
        assertEquals("a try again went without it", List(tries) { "n1" }, asked.toList())
        onMain { page.reload() }
        waitFor("Try Again") { asked.size > tries }
        assertEquals("Try Again went without it", "n1", asked.last())
    }

    /**
     * A tapped page whose node answers that it's another (a 409 other_node, as a stale map's tap
     * gets) is stopped and isn't tried again: the host's node changed (AppModel.otherNode, which
     * renews and opens the start page).
     */
    @Test
    fun testAStaleMapsTapRenewsAndOpensTheStartPage() {
        val changed = CopyOnWriteArrayList<String>()
        onMain { pool.otherNode = { changed += it.host } }
        val app = recipes()
        val asked = AtomicInteger()
        val page = open(app) { request ->
            if (request.url.path != "/today") return@open live()
            asked.incrementAndGet()
            WebResourceResponse("text/plain", "utf-8", 409, "Conflict", mapOf(ConnectorError.header to ConnectorError.OtherNode.code, "Cache-Control" to "no-store"), "other node".byteInputStream())
        }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        onMain { page.open("${app.startURL}today", "n1") }
        waitFor("the change of node") { changed.isNotEmpty() }
        assertEquals(listOf(app.host), changed.toList())
        Thread.sleep(1_000)
        assertEquals(1, asked.get())
    }

    /**
     * Only the tapped page skips the cache: with its load still pinned (a 204, which never commits),
     * the page's own load of another page goes as ever.
     */
    @Test
    fun testOnlyTheTappedPageSkipsTheCache() {
        val app = recipes()
        val page = open(app) { request -> if (request.url.path == "/today") noContent() else live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        onMain { page.open("${app.startURL}today", "n1") }
        waitFor("the tapped load") { onMain { page.view.settings.cacheMode } == WebSettings.LOAD_NO_CACHE }
        Thread.sleep(1_000)
        evaluate(page.view, "location.href = '/other'; 1")
        waitFor("the page's own load") { onMain { page.view.url }?.endsWith("/other") == true }
        assertEquals(WebSettings.LOAD_DEFAULT, onMain { page.view.settings.cacheMode })
    }

    /**
     * Back from a page while the tapped one is still pinned (a 204, which never commits) goes as
     * ever: WebView never asks shouldOverrideUrlLoading about it.
     */
    @Test
    fun testBackDuringATapGoesAsEver() {
        val app = recipes()
        val page = open(app) { request -> if (request.url.path == "/today") noContent() else live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        evaluate(page.view, "location.href = '/other'; 1")
        waitFor("the page's own load") { onMain { page.view.url }?.endsWith("/other") == true && onMain { page.view.progress } == 100 }
        onMain { page.open("${app.startURL}today", "n1") }
        waitFor("the tapped load") { onMain { page.view.settings.cacheMode } == WebSettings.LOAD_NO_CACHE }
        Thread.sleep(1_000)
        evaluate(page.view, "history.back(); 1")
        waitFor("Back") { onMain { page.view.url }?.endsWith("/other") == false }
        assertEquals(WebSettings.LOAD_DEFAULT, onMain { page.view.settings.cacheMode })
    }

    /**
     * An app's own 409 other_node, on loads that named no node (a link's, a reload), changes
     * nothing: no close, no wipe, no renewal. An older connector lets an app's answer through as
     * it was sent.
     */
    @Test
    fun testAForgedOtherNodeOnALoadThatNamedNoNodeChangesNothing() {
        val changed = CopyOnWriteArrayList<String>()
        onMain { pool.otherNode = { changed += it.host } }
        val app = recipes()
        val named = CopyOnWriteArrayList<String?>()
        val page = open(app) { request ->
            if (request.url.path != "/today") return@open live()
            named += request.requestHeaders.entries.firstOrNull { it.key.equals(AppPage.NODE_HEADER, ignoreCase = true) }?.value
            WebResourceResponse("text/plain", "utf-8", 409, "Conflict", mapOf(ConnectorError.header to ConnectorError.OtherNode.code, "Cache-Control" to "no-store"), "other node".byteInputStream())
        }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        evaluate(page.view, "location.href = '/today'; 1")
        waitFor("the link's load") { named.size == 1 && onMain { page.view.progress } == 100 }
        onMain { page.reload() }
        waitFor("the reload") { named.size == 2 }
        Thread.sleep(1_000)
        assertEquals(listOf<String>(), changed.toList())
        assertEquals(listOf<String?>(null, null), named.toList())
    }

    /**
     * A page whose first load starts while its host's node changes waits for what the phone kept
     * from the old node to go (WebViewPool.afterNodeChange, which PushRegistration.afterNodeChange
     * answers: PushTests' testAChangeOfNodeHoldsLoadsUntilItsWipeEnds).
     */
    @Test
    fun testALoadAtTheVerdictSeesNoOldData() {
        val wiped = CompletableDeferred<Unit>()
        onMain { pool.afterNodeChange = { wiped.await() } }
        val asked = AtomicInteger()
        val page = open(WebApp(name = "Recipe Box", startURL = URI("https://laptop.tailabc123.ts.net/"))) {
            asked.incrementAndGet()
            live()
        }
        Thread.sleep(1_000)
        assertEquals("loaded before the wipe ended", 0, asked.get())
        wiped.complete(Unit)
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
    }

    /**
     * What a change of node costs an honest owner, as at the first share, in the app's store: its
     * page's own data stays (cookies, localStorage, IndexedDB) while its cache goes
     * (WebProfiles.clearReplayed). Through a test server, in the store's profile.
     */
    @Test
    fun testAFirstShareCostsOnePageCloseAndKeepsCookiesAndStorage() {
        val app = recipes()
        val mailbox = Mailbox("https://relay.test/", { FetchResponse(404) }, CopyStore.shared, MailboxLedger(File(temp.root, "mailbox.json")), File(temp.root, "staged"), Sealing.GoCore)
        val webData = WebProfiles(context, discard = {}, mailbox = mailbox, forgetPush = {})
        NodeServer(mapOf("/" to "200 OK\r\nCache-Control: max-age=600")).use { server ->
            useProxy("http://127.0.0.1:${server.port}")
            val (view, finished) = bareView(WebProfiles.profileName(app.dataStoreID))
            try {
                for (path in listOf("/", "/blank", "/")) load(view, finished, server.url(path))
                assertEquals("a plain load comes from the cache", 1, server.gets("/"))
                evaluate(
                    view,
                    """
                    document.cookie = 'a=1; max-age=3600'
                    localStorage.setItem('a', '1')
                    const open = indexedDB.open('kept', 1)
                    open.onupgradeneeded = () => open.result.createObjectStore('s')
                    open.onsuccess = () => {
                        const put = open.result.transaction('s', 'readwrite')
                        put.objectStore('s').put('1', 'a')
                        put.oncomplete = () => { open.result.close(); window.kept = true }
                    }
                    1
                    """.trimIndent(),
                )
                waitFor("IndexedDB") { evaluate(view, "window.kept === true") == "true" }
                runBlocking { webData.clearReplayed(app.dataStoreID) }
                for (path in listOf("/blank", "/")) load(view, finished, server.url(path))
                assertEquals("the cache stayed", 2, server.gets("/"))
                evaluate(
                    view,
                    """
                    const open = indexedDB.open('kept', 1)
                    open.onsuccess = () => {
                        const get = open.result.transaction('s').objectStore('s').get('a')
                        get.onsuccess = () => { open.result.close(); window.kept = [document.cookie, localStorage.getItem('a'), get.result].join(' ') }
                    }
                    1
                    """.trimIndent(),
                )
                waitFor("the read") { evaluate(view, "typeof window.kept") == "string" }
                assertEquals("cookies, localStorage and IndexedDB stay", "a=1 1 1", evaluate(view, "window.kept"))
            } finally {
                onMain { view.destroy() }
                useProxy("http://${TailnetCore.proxyAddress}")
            }
        }
    }

    /**
     * Apps get no service worker (NoServiceWorkers): a page that reaches the real
     * navigator.serviceWorker past page.js, through a frame's first, empty document, can't
     * register one, since its profile's worker client refuses the script before it leaves the
     * phone. Through a test server, in the app's store, with the app view's settings and page.js.
     */
    @Test
    fun testAWorkerAPageReachesPastThePageScriptIsRefused() {
        val app = recipes()
        val page = """
            <!doctype html><meta charset="utf-8"><title>page</title><body>
            <script>
            const early = document.body.appendChild(Object.assign(document.createElement("iframe"), { src: "/frame" }));
            window.hidden = !("serviceWorker" in navigator);
            let container = null;
            try {
              container = Object.getOwnPropertyDescriptor(early.contentWindow.Navigator.prototype, "serviceWorker").get.call(navigator);
            } catch (e) {
              window.why = String(e);
            }
            window.reached = !!container && typeof container.register === "function";
            if (window.reached) container.register("/sw.js").then(() => { window.outcome = "registered" }, e => { window.outcome = "refused: " + e.message });
            </script>
        """.trimIndent()
        NodeServer(emptyMap(), mapOf("/" to page, "/sw.js" to "self.oninstall = () => self.skipWaiting()")).use { server ->
            useProxy("http://127.0.0.1:${server.port}")
            val (view, finished) = bareView(WebProfiles.profileName(app.dataStoreID))
            try {
                onMain {
                    WebViewSetup.configure(view)
                    WebViewCompat.addDocumentStartJavaScript(view, PageBridge.script(context), setOf("*"))
                }
                load(view, finished, server.url("/"))
                assertEquals("page.js hid it", "true", evaluate(view, "String(window.hidden)"))
                assertEquals("the page reached it anyway: ${evaluate(view, "String(window.why)")}", "true", evaluate(view, "String(window.reached)"))
                waitFor("the registration's end") { evaluate(view, "typeof window.outcome") == "string" }
                val outcome = evaluate(view, "window.outcome").orEmpty()
                assertTrue("not refused by the worker client: $outcome", outcome.startsWith("refused") && "403" in outcome)
                assertEquals("the worker's script left the phone", 0, server.gets("/sw.js"))
            } finally {
                onMain { view.destroy() }
                useProxy("http://${TailnetCore.proxyAddress}")
            }
        }
    }

    /**
     * A change of node while WebView isn't started clears the store's cache at its next start,
     * before any page loads (WebProfiles.clearReplayed queues it, and the start runs the queue).
     */
    @Test
    fun testACacheClearQueuedBeforeWebViewStartsRunsAtItsStart() {
        val app = recipes()
        val profile = WebProfiles.profileName(app.dataStoreID)
        val mailbox = Mailbox("https://relay.test/", { FetchResponse(404) }, CopyStore.shared, MailboxLedger(File(temp.root, "mailbox.json")), File(temp.root, "staged"), Sealing.GoCore)
        val notStarted = WebProfiles(context, discard = {}, mailbox = mailbox, forgetPush = {}, ready = { false })
        NodeServer(mapOf("/" to "200 OK\r\nCache-Control: max-age=600")).use { server ->
            useProxy("http://127.0.0.1:${server.port}")
            val (view, finished) = bareView(profile)
            try {
                for (path in listOf("/", "/blank", "/")) load(view, finished, server.url(path))
                assertEquals("a plain load comes from the cache", 1, server.gets("/"))
                runBlocking { notStarted.clearReplayed(app.dataStoreID) }
                for (path in listOf("/blank", "/")) load(view, finished, server.url(path))
                assertEquals("cleared before the start", 1, server.gets("/"))
                onMain { WebViewSetup.runQueued(context) }
                for (path in listOf("/blank", "/")) load(view, finished, server.url(path))
                assertEquals("the cache stayed", 2, server.gets("/"))
            } finally {
                onMain { view.destroy() }
                useProxy("http://${TailnetCore.proxyAddress}")
            }
        }
    }

    /**
     * A plain view with a page's downloads on it, its page and files from a test server that
     * plays the proxy for the view and for the downloads' refetch, at localhost, which the debug
     * build lets through in plain HTTP, since a page's answers here can't be a redirect. /r
     * redirects to another origin (10.0.2.2, the same server through the proxy), /hop to /r, and
     * /same to the app's own /export.csv. [test] gets the view, the host and path of each request
     * the server took and of each the refetch sent, and the files that came.
     */
    private fun redirectedDownloads(test: (view: WebView, asked: List<String>, refetched: List<String>, files: () -> List<File>) -> Unit) {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val asked = CopyOnWriteArrayList<String>()
        thread(isDaemon = true) {
            runCatching {
                while (true) server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    val target = URI(reader.readLine().orEmpty().split(" ")[1])
                    generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.toList()
                    asked += "${target.host}${target.path}"
                    val (head, body) = when (target.path) {
                        "/r" -> "302 Found\r\nLocation: http://10.0.2.2:$port/export.csv" to ""
                        "/hop" -> "302 Found\r\nLocation: /r" to ""
                        "/same" -> "302 Found\r\nLocation: /export.csv" to ""
                        "/export.csv" -> "200 OK\r\nContent-Type: text/csv\r\nContent-Disposition: attachment; filename=export.csv" to "a,b"
                        else -> "200 OK\r\nContent-Type: text/html" to "<h1>Notes</h1>"
                    }
                    socket.getOutputStream().write("HTTP/1.1 $head\r\nCache-Control: no-store\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
                }
            }
        }
        useProxy("http://127.0.0.1:$port")
        val id = UUID.randomUUID()
        val refetched = CopyOnWriteArrayList<String>()
        val refetch = PageDownloads.client(
            OkHttpClient.Builder().proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port)))
                .addInterceptor { chain -> chain.request().url.let { refetched += "${it.host}${it.encodedPath}" }; chain.proceed(chain.request()) },
            CookieJar.NO_COOKIES,
        )
        val view = onMain {
            WebView(context).apply {
                WebViewSetup.configure(this)
                webViewClient = TestWebViewClient()
                setDownloadListener(
                    PageDownloads(id, URI("http://localhost:$port/"), File(temp.root, "downloads"), scope, mayStart = { true }, client = { refetch }, freeBytes = { Long.MAX_VALUE / 2 }),
                )
                loadUrl("http://localhost:$port/")
            }
        }
        try {
            waitFor("the page") { evaluate(view, "document.body ? document.body.innerText : ''") == "Notes" }
            test(view, asked, refetched) { DownloadShelf.waiting.value[id].orEmpty().map { it.file } }
        } finally {
            onMain { view.destroy() }
            DownloadShelf.drop(id)
            useProxy("http://${TailnetCore.proxyAddress}")
            server.close()
        }
    }

    /** A script's click on an `<a download>` for [path]. */
    private fun clickDownload(view: WebView, path: String) =
        evaluate(view, "{ const a = document.createElement('a'); a.href = '$path'; a.download = ''; document.body.append(a); a.click() }; 1")

    /**
     * A download the app's server redirects to another origin, at once or after a hop on its
     * own, makes no file. Unlike WebKit, WebView follows the redirect itself, asking the other
     * server as a page's own load would, and names where it ended, which PageDownloads refuses
     * as another site's, so its refetch never asks there.
     */
    @Test
    fun testADownloadRedirectedOffTheAppsOriginStops() = redirectedDownloads { view, asked, refetched, files ->
        for ((count, path) in listOf("/r", "/hop").withIndex()) {
            clickDownload(view, path)
            waitFor("$path: the download") { asked.count { it == "localhost/r" } == count + 1 }
            waitFor("$path: WebView following the redirect") { asked.count { it == "10.0.2.2/export.csv" } == count + 1 }
            Thread.sleep(2_000)
            assertTrue("$path: another origin's file came as the app's", files().isEmpty())
            assertTrue("$path: the refetch followed it: $refetched", refetched.none { it.startsWith("10.0.2.2") })
        }
    }

    /** A download the app's server redirects on its own origin comes: WebView names where it ended, the app's own file, which the refetch takes. */
    @Test
    fun testADownloadRedirectedOnTheAppsOriginComes() = redirectedDownloads { view, _, refetched, files ->
        clickDownload(view, "/same")
        waitFor("the redirected file") { files().map { it.name } == listOf("export.csv") }
        assertEquals("a,b", files().single().readText())
        assertEquals(listOf("localhost/export.csv"), refetched)
    }

    private fun useProxy(address: String) {
        val set = CountDownLatch(1)
        onMain { WebViewSetup.overrideProxy(context, address) { set.countDown() } }
        assertTrue(set.await(5, TimeUnit.SECONDS))
    }

    /**
     * Recipe Box, on the owner's laptop, with a copy on the phone. Its store is listed, as the
     * launch's sweep of stores no app uses would take the copy, and the test's end removes it.
     */
    private fun recipes(copy: List<Answer> = recipeBox, fetched: Instant = Instant.now()): WebApp {
        val listed = onMain { OvenlightApp.model.registry.add(URI("https://laptop.tailabc123.ts.net/")) }
        return WebApp(name = "Recipe Box", startURL = listed.startURL, discovered = true, id = listed.id, dataStoreID = listed.dataStoreID).also {
            saveCopy(copy, CopyStore.shared, it.dataStoreID, fetched)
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
        then: AppPage.() -> Unit = {},
        answers: AppPage.(WebResourceRequest) -> WebResourceResponse?,
    ): AppPage = onMain {
        connectHere(app, online, reachable, appIsUp)
        pool.page(app).apply {
            testAnswers = { answers(this, it) }
            then()
        }
    }

    /** The owner's node, as [open] has it, before any page opens. */
    private fun connect(app: WebApp, online: Boolean = true, reachable: () -> Boolean = { true }, appIsUp: () -> Boolean = { true }) =
        onMain { connectHere(app, online, reachable, appIsUp) }

    /** [connect], on the main thread already. */
    private fun connectHere(app: WebApp, online: Boolean, reachable: () -> Boolean, appIsUp: () -> Boolean) {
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
    }

    private fun live() = WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), "<h1>Live</h1>".byteInputStream())

    /** [recipes] with no copy on the phone, as a guest's whose owner keeps none for guests. */
    private fun recipesWithNoCopy(): WebApp = recipes().also { CopyStore.shared.remove(it.dataStoreID) }

    /**
     * While [reachable] says the computer is away, it takes each request and never answers, until
     * the node's quick session ([NodeManager.fetch]) would give up on it, as a computer asleep or a
     * connector paused does. [open] sets the answers this wraps.
     */
    private fun silentWhileAway(reachable: AtomicBoolean) = onMain {
        val answer = clients.respond!!
        clients.answering = { request ->
            if (reachable.get()) {
                answer(request)
            } else {
                delay(SILENT_MILLIS)
                null
            }
        }
    }

    /**
     * A live page with no copy, back on screen with its computer gone, once its return check has
     * ended saying it can't reach the computer, and the computer's [AtomicBoolean] to bring it back.
     */
    private fun cantReachWithNoCopy(): Pair<AppPage, AtomicBoolean> {
        val app = recipesWithNoCopy()
        val reachable = AtomicBoolean(true)
        val page = open(app, reachable = reachable::get) { live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        reachable.set(false)
        onMain { pool.onScreen = app.id }
        assertTrue("a page with no copy didn't check on its return", onMain { page.checksStillLive })
        waitFor("the check's probes", 20_000) { onMain { !page.checksStillLive } }
        assertTrue("a page with no copy didn't say it can't reach its computer", onMain { page.calls.value.failing })
        return page to reachable
    }

    /** The connector's answer for an app that isn't running. */
    private fun appDown() = WebResourceResponse("text/plain", "utf-8", 502, "Bad Gateway", mapOf(ConnectorError.header to "unavailable", "Cache-Control" to "no-store"), "unavailable".byteInputStream())

    /**
     * A computer listed offline by a map poll that ended: the node, out of its poll for a minute
     * in front, restarts, and the app behind Can't Reach opens through the fresh node with no
     * Try Again.
     */
    @Test
    fun testAComputerListedOffByAStaleMapOpensOnceTheNodeRestarts() {
        // An app with no copy, whose page says it can't reach the computer.
        val app = WebApp(name = "Recipe Box", startURL = URI("https://laptop.tailabc123.ts.net/"))
        val answering = AtomicBoolean(true)
        onMain {
            clients.status[Membership.ownerID] = status(
                "Running", self = """"Self":{"HostName":"phone","DNSName":"phone.tailabc123.ts.net.","Online":true,"UserID":1},""",
                peers = """"k1":{"HostName":"laptop","DNSName":"laptop.tailabc123.ts.net.","Online":true,"UserID":1}""",
            )
            clients.respond = { if (answering.get()) FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray()) else null }
            nodes.rememberOwnerSuffix("tailabc123.ts.net")
            nodes.enableOwner()
        }
        waitFor("the node ready") { onMain { nodes.owner.state.value == NodeState.Ready } }
        // The map poll ends, and the node goes on listing the computer as it last was: offline.
        answering.set(false)
        onMain {
            clients.status[Membership.ownerID] = status(
                "Running", self = """"Self":{"HostName":"phone","DNSName":"phone.tailabc123.ts.net.","Online":false,"UserID":1},""",
                peers = """"k1":{"HostName":"laptop","DNSName":"laptop.tailabc123.ts.net.","Online":false,"UserID":1}""",
            )
        }
        waitFor("the stale listing", millis = 15_000) { onMain { nodes.owner.isListedOffline(app.host) } }
        // On screen, where Can't Reach shows.
        val page = onMain {
            pool.page(app).apply { testAnswers = { live() } }.also { pool.onScreen = app.id }
        }
        waitFor("Can't Reach at once", millis = 5_000) { onMain { page.gate.value == AppLoadGate.Unreachable } }
        waitFor("the stale node restarted", millis = 80_000) { onMain { clients.nodes.size == 2 } }
        // The fresh node comes up with its computer listed and answering.
        onMain {
            clients.status[Membership.ownerID] = status(
                "Running", self = """"Self":{"HostName":"phone","DNSName":"phone.tailabc123.ts.net.","Online":true,"UserID":1},""",
                peers = """"k1":{"HostName":"laptop","DNSName":"laptop.tailabc123.ts.net.","Online":true,"UserID":1}""",
            )
        }
        answering.set(true)
        waitFor("the live page", millis = 20_000) { onMain { page.hasLoadedOnce.value } }
    }

    /**
     * [app]'s computer, answering until the node is ready, then silent, with every request taking
     * the 8 seconds a call through the node may: an app's check has just missed it. Returns the
     * addresses asked from then on.
     */
    private fun justMissed(app: WebApp): MutableList<String> {
        val reachable = AtomicBoolean(true)
        connect(app, reachable = reachable::get)
        waitFor("the node ready") { onMain { nodes.owner.state.value == NodeState.Ready } }
        reachable.set(false)
        assertEquals(Reach.Unreachable, runBlocking(Dispatchers.Main) { nodes.owner.canReach(app) })
        val asked = CopyOnWriteArrayList<String>()
        clients.answering = { request ->
            asked += request.url.toString()
            delay(8_000)
            null
        }
        return asked
    }

    /** An app whose computer missed under 90 seconds ago opens its copy without a probe first. */
    @Test
    fun testAnAppWhoseComputerJustMissedOpensItsCopyAtOnce() {
        val app = recipes()
        justMissed(app)
        assertTrue(onMain { nodes.owner.missedLately(app.host) })
        val opened = SystemClock.elapsedRealtime()
        val page = onMain { pool.page(app).apply { testAnswers = { if (copyMade.value == null) live() else null } } }
        waitFor("the copy", millis = 7_000) { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        assertTrue("before a probe could miss", SystemClock.elapsedRealtime() - opened < 8_000)
        assertEquals(AppLoadGate.Copy, onMain { page.gate.value })
    }

    /** A miss from longer ago than 90 seconds tells nothing: the gate probes before the copy opens. */
    @Test
    fun testAnOldMissStillProbesFirst() {
        val app = recipes()
        val asked = justMissed(app)
        clockAhead.set(MembershipNode.MISSED_LATELY_MILLIS + 1_000)
        assertFalse(onMain { nodes.owner.missedLately(app.host) })
        asked.clear()
        val page = onMain { pool.page(app).apply { testAnswers = { if (copyMade.value == null) live() else null } } }
        waitFor("the gate's probe") { asked.any { it.endsWith(OvenlightManifest.path) } }
        Thread.sleep(5_000)
        assertNull("no copy while the probe is out", onMain { page.copyMade.value })
        assertEquals(AppLoadGate.Probing, onMain { page.gate.value })
        waitFor("the copy once it misses", millis = 30_000) { onMain { page.copyMade.value != null } }
    }

    /**
     * [app]'s node ready with its computer answering, then silent from here on, each probe taking
     * 2 seconds to miss, with nothing known of a miss before. Returns the addresses asked.
     */
    private fun goneQuiet(app: WebApp): MutableList<String> {
        connect(app)
        waitFor("the node ready") { onMain { nodes.owner.state.value == NodeState.Ready } }
        assertFalse(onMain { nodes.owner.missedLately(app.host) })
        val asked = CopyOnWriteArrayList<String>()
        clients.answering = { request ->
            asked += request.url.toString()
            delay(2_000)
            null
        }
        return asked
    }

    /** With nothing known of its computer, an app with a copy shows it once the gate's first probe misses. */
    @Test
    fun testACopyOpensAfterTheFirstMissedProbe() {
        val app = recipes()
        val asked = goneQuiet(app)
        val opened = SystemClock.elapsedRealtime()
        val page = onMain { pool.page(app).apply { testAnswers = { if (copyMade.value == null) live() else null } } }
        waitFor("the copy", millis = 8_000) { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        assertTrue("well before the reach limit", SystemClock.elapsedRealtime() - opened < 8_000)
        assertEquals(AppLoadGate.Copy, onMain { page.gate.value })
        assertTrue(asked.any { it.endsWith(OvenlightManifest.path) })
    }

    /**
     * As a copy's page first shows, the handle spells out when the copy was saved for 4 seconds,
     * then says its short tag. Looking, Not saved and the offer to go live keep their own tags.
     */
    @Test
    fun testACopysTagSpellsItselfOutAtFirst() {
        val app = recipes()
        goneQuiet(app)
        val page = onMain { pool.page(app).apply { testAnswers = { if (copyMade.value == null) live() else null } } }
        waitFor("the copy's page", millis = 8_000) { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        assertTrue("spelled out as it shows", onMain { page.spellsOutCopy.value })
        val shown = SystemClock.elapsedRealtime()
        waitFor("the short tag", millis = 6_000) { onMain { !page.spellsOutCopy.value } }
        assertTrue("for its 4 seconds", SystemClock.elapsedRealtime() - shown >= CopyLabel.SPELLED_OUT_MILLIS - 500)
        val made = onMain { page.copyMade.value!! }
        val spelled = CopyLabel.of(made, owner = null, looking = false, notSaved = false, hours24 = false, spelledOut = true)
        assertEquals(spelled.text, spelled.handleTag)
        assertEquals(ConnectionCopy.lookingTag, CopyLabel.of(made, null, looking = true, notSaved = false, hours24 = false, spelledOut = true).handleTag)
        assertEquals(ConnectionCopy.notSavedTag, CopyLabel.of(made, null, looking = false, notSaved = true, hours24 = false, spelledOut = true).handleTag)
        // The offer to go live never spells itself out in the handle.
        assertEquals(ConnectionCopy.goLive, CopyLabel.of(made, null, looking = false, notSaved = false, hours24 = false, spelledOut = true, goLive = app.name).handleTag)
    }

    /**
     * A first load that reached the computer and failed reopens the gate, and a miss then doesn't
     * open the copy at once: the gate probes on, as it would for an app without one.
     */
    @Test
    fun testAMissAfterAFailedLoadDoesntOpenTheCopyAtOnce() {
        val app = recipes()
        connect(app)
        waitFor("the node ready") { onMain { nodes.owner.state.value == NodeState.Ready } }
        // The gate's first probe answers, and every probe after it is refused at once.
        val probes = AtomicInteger()
        onMain {
            val answer = clients.respond!!
            clients.answering = { request ->
                if (request.url.toString().endsWith(OvenlightManifest.path) && probes.getAndIncrement() > 0) null else answer(request)
            }
        }
        // The page's load goes to a proxy nobody listens on: a connection error, which reopens the gate.
        val closed = ServerSocket(0).use { it.localPort }
        useProxy("http://127.0.0.1:$closed")
        try {
            val page = onMain { pool.page(app).apply { testAnswers = { null } } }
            waitFor("two refused probes after the failed load", millis = 15_000) { probes.get() >= 3 }
            Thread.sleep(500)
            assertNull("no copy at once", onMain { page.copyMade.value })
            assertEquals(AppLoadGate.Probing, onMain { page.gate.value })
        } finally {
            useProxy("http://${TailnetCore.proxyAddress}")
        }
    }

    /** An app without a copy probes on to the reach limit, then says it can't reach the computer. */
    @Test
    fun testAnAppWithoutACopyKeepsProbingToItsLimit() {
        val app = recipes()
        CopyStore.shared.remove(app.dataStoreID)
        val asked = goneQuiet(app)
        val page = onMain { pool.page(app).apply { testAnswers = { live() } } }
        Thread.sleep(6_000)
        assertEquals("still probing after a miss", AppLoadGate.Probing, onMain { page.gate.value })
        assertTrue(asked.count { it.endsWith(OvenlightManifest.path) } >= 2)
        waitFor("Can't Reach at the limit", millis = 15_000) { onMain { page.gate.value == AppLoadGate.Unreachable } }
        assertNull(onMain { page.copyMade.value })
    }

    /**
     * An open carrying a share probes on past a miss, since its copy would drop the share: the
     * share is still waiting after the first probe misses, and goes once the second answers.
     */
    @Test
    fun testAnOpenCarryingAShareStillProbesToItsLimit() {
        val app = recipes()
        connect(app)
        waitFor("the node ready") { onMain { nodes.owner.state.value == NodeState.Ready } }
        // The first probe misses at once; the second takes 3 seconds to answer.
        val probes = AtomicInteger()
        onMain {
            val answer = clients.respond!!
            clients.answering = { request ->
                if (!request.url.toString().endsWith(OvenlightManifest.path)) {
                    answer(request)
                } else if (probes.getAndIncrement() == 0) {
                    null
                } else {
                    delay(3_000)
                    answer(request)
                }
            }
        }
        val page = onMain {
            pool.page(app).apply {
                testAnswers = { request -> if (request.url.path == "/share") thanks() else live() }
                share(shareTo(app))
            }
        }
        waitFor("the second probe") { probes.get() >= 2 }
        Thread.sleep(1_500)
        assertNotNull("still waiting after the miss", onMain { page.pendingShare })
        assertNull(onMain { page.copyMade.value })
        waitFor("the share's page", millis = 15_000) { evaluate(page.view, "document.title") == "Thanks" }
        assertNull(onMain { page.copyMade.value })
        assertNull(pool.shareFailure.value)
    }

    /**
     * A node still retrying, since another computer listed online doesn't answer, with this app's
     * computer listed offline: the app says at once that it can't reach the computer, and opens
     * once the computer answers.
     */
    @Test
    fun testARetryingNodeGivesUpAtOnceForAComputerListedOffline() {
        val app = recipes()
        CopyStore.shared.remove(app.dataStoreID)
        val answering = AtomicBoolean(false)
        val desk = """"k2":{"HostName":"desk","DNSName":"desk.tailabc123.ts.net.","Online":true,"UserID":1}"""
        onMain {
            clients.status[Membership.ownerID] = status(
                "Running", self = """"Self":{"HostName":"phone","DNSName":"phone.tailabc123.ts.net.","Online":true,"UserID":1},""",
                peers = """"k1":{"HostName":"laptop","DNSName":"laptop.tailabc123.ts.net.","Online":false,"UserID":1},$desk""",
            )
            clients.respond = { request ->
                if (answering.get() && request.url.toString() == "${app.startURL}.well-known/ovenlight.json") {
                    FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray())
                } else {
                    null
                }
            }
            nodes.rememberOwnerSuffix("tailabc123.ts.net")
            nodes.enableOwner()
        }
        waitFor("the node retrying", millis = 15_000) { onMain { nodes.owner.state.value is NodeState.Retrying } }
        assertTrue(onMain { nodes.owner.isListedOffline(app.host) })
        val opened = SystemClock.elapsedRealtime()
        // On screen, where Can't Reach shows and its quiet retries go on.
        val page = onMain { pool.page(app).apply { testAnswers = { live() } }.also { pool.onScreen = app.id } }
        waitFor("Can't Reach", millis = 3_000) { onMain { page.gate.value == AppLoadGate.Unreachable } }
        assertTrue("before the node's wait", SystemClock.elapsedRealtime() - opened < KeepWarm.nodeWait.inWholeMilliseconds)
        onMain {
            clients.status[Membership.ownerID] = status(
                "Running", self = """"Self":{"HostName":"phone","DNSName":"phone.tailabc123.ts.net.","Online":true,"UserID":1},""",
                peers = """"k1":{"HostName":"laptop","DNSName":"laptop.tailabc123.ts.net.","Online":true,"UserID":1},$desk""",
            )
        }
        answering.set(true)
        waitFor("the live page", millis = 30_000) { onMain { page.hasLoadedOnce.value } }
    }

    /**
     * A node still retrying, with this app's computer listed offline, and an open carrying a
     * share: the share keeps waiting, where the copy or Can't Reach at once would drop it.
     */
    @Test
    fun testARetryingNodeKeepsAWaitingShareForAComputerListedOffline() {
        val app = recipes()
        val desk = """"k2":{"HostName":"desk","DNSName":"desk.tailabc123.ts.net.","Online":true,"UserID":1}"""
        onMain {
            clients.status[Membership.ownerID] = status(
                "Running", self = """"Self":{"HostName":"phone","DNSName":"phone.tailabc123.ts.net.","Online":true,"UserID":1},""",
                peers = """"k1":{"HostName":"laptop","DNSName":"laptop.tailabc123.ts.net.","Online":false,"UserID":1},$desk""",
            )
            clients.respond = { null }
            nodes.rememberOwnerSuffix("tailabc123.ts.net")
            nodes.enableOwner()
        }
        waitFor("the node retrying", millis = 15_000) { onMain { nodes.owner.state.value is NodeState.Retrying } }
        assertTrue(onMain { nodes.owner.isListedOffline(app.host) })
        val page = onMain {
            pool.page(app).apply {
                testAnswers = { live() }
                share(shareTo(app))
            }.also { pool.onScreen = app.id }
        }
        Thread.sleep(1_500)
        assertTrue("still retrying", onMain { nodes.owner.state.value is NodeState.Retrying })
        assertNotNull("the share still waiting", onMain { page.pendingShare })
        assertNull("no copy", onMain { page.copyMade.value })
        assertNotEquals("no Can't Reach", AppLoadGate.Unreachable, onMain { page.gate.value })
    }

    /** A node that failed to start, and isn't stuck: the app's copy shows at once, without the node's wait. */
    @Test
    fun testAFailedNodeShowsTheCopyAtOnce() {
        val app = recipes()
        onMain {
            clients.startError = "tsnet: listen failed"
            clients.status[Membership.ownerID] = status("Running", self = """"Self":{"HostName":"phone","DNSName":"phone.tailabc123.ts.net.","Online":true,"UserID":1},""")
            nodes.rememberOwnerSuffix("tailabc123.ts.net")
            nodes.enableOwner()
        }
        waitFor("the node failed") { onMain { nodes.owner.state.value.let { it is NodeState.Failed && !it.isStuck } } }
        val opened = SystemClock.elapsedRealtime()
        val page = onMain { pool.page(app).apply { testAnswers = { live() } } }
        waitFor("the copy", millis = 4_000) { onMain { page.copyMade.value != null } }
        assertTrue("before the node's wait", SystemClock.elapsedRealtime() - opened < KeepWarm.nodeWait.inWholeMilliseconds)
    }

    /**
     * A node that failed to start, and isn't stuck, and an open carrying a share with a copy on
     * hand: the share keeps waiting, and the copy shows only after the node's wait, as before.
     */
    @Test
    fun testAFailedNodeKeepsAWaitingShareForItsMoment() {
        val app = recipes()
        onMain {
            clients.startError = "tsnet: listen failed"
            clients.status[Membership.ownerID] = status("Running", self = """"Self":{"HostName":"phone","DNSName":"phone.tailabc123.ts.net.","Online":true,"UserID":1},""")
            nodes.rememberOwnerSuffix("tailabc123.ts.net")
            nodes.enableOwner()
        }
        waitFor("the node failed") { onMain { nodes.owner.state.value.let { it is NodeState.Failed && !it.isStuck } } }
        assertTrue("a copy on hand", onMain { KeepWarm.isAvailable(app) && CopyStore.shared.stamp(app.dataStoreID) != null })
        val opened = SystemClock.elapsedRealtime()
        val page = onMain {
            pool.page(app).apply {
                testAnswers = { live() }
                share(shareTo(app))
            }
        }
        Thread.sleep(1_500)
        assertNotNull("the share still waiting", onMain { page.pendingShare })
        assertNull("no copy yet", onMain { page.copyMade.value })
        waitFor("the copy", millis = 10_000) { onMain { page.copyMade.value != null } }
        assertTrue("after the node's wait", SystemClock.elapsedRealtime() - opened >= KeepWarm.nodeWait.inWholeMilliseconds - 250)
    }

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
     * A live page whose own calls stop reaching its computer says so once a look still can't
     * reach it a moment later, never for a call before the page loaded, nor for another
     * host's. A call that reaches it clears it, and so does Try again once the computer is back.
     */
    @Test
    fun testALivePagesCallsThatCantReachItsComputerSaySo() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val host = Discovery.normalizedHost(app.host)
        lateinit var before: CallWatch
        val page = open(app, reachable = reachable::get, then = {
            pool.called(routeKey, host, reached = false)
            before = calls.value
        }) { live() }
        assertEquals("a miss before the page loaded", CallWatch(), before)
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        reachable.set(false)
        val back = onMain {
            pool.onScreen = app.id
            // Only the calls' look: the live check would swap the page for its copy.
            page.endLiveCheck()
            pool.called(page.routeKey, "cdn.example.com", reached = false)
            pool.called("app-another", host, reached = false)
            assertEquals("another host's call, and another page's", CallWatch(), page.calls.value)
            pool.called(page.routeKey, host, reached = false)
            assertNotNull(page.calls.value.missedSince)
            assertFalse("one call that missed", page.calls.value.failing)
            page.backLive.value
        }
        waitFor("can't reach", 6_000) { onMain { page.calls.value.failing } }
        onMain {
            pool.called(page.routeKey, host, reached = true)
            assertFalse(page.calls.value.failing)
            assertNull(page.calls.value.missedSince)
            assertEquals(back + 1, page.backLive.value)
        }
        Thread.sleep(CallWatch.confirm.inWholeMilliseconds)
        onMain { pool.called(page.routeKey, host, reached = false) }
        waitFor("can't reach again", 6_000) { onMain { page.calls.value.failing } }
        reachable.set(true)
        onMain {
            page.tryCallsAgain()
            assertTrue(page.calls.value.looking)
        }
        waitFor("Try again reached the computer", 3_000) { onMain { page.calls.value.missedSince == null } }
        onMain {
            assertFalse(page.calls.value.failing)
            assertFalse(page.calls.value.looking)
            assertEquals(back + 2, page.backLive.value)
        }
    }

    /**
     * A live page's calls that miss because the owner stopped sharing the app, which its computer
     * answers as "not invited", take the app away as the load gate does, rather than counting
     * the computer reached and leaving a page whose calls all fail.
     */
    @Test
    fun testALivePagesLookThatFindsTheShareEndedTakesTheAppAway() {
        // Its own registry: the app's real guests sweep a shared app that their membership store doesn't know.
        val registry = AppRegistry(
            File(temp.root, "guest-apps"), session = { null },
            webData = object : AppRegistry.WebData {
                override fun discard(app: UUID) {}
                override suspend fun clear(store: UUID) {}
                override suspend fun delete(store: UUID) {}
                override suspend fun stores(): List<UUID> = emptyList()
            },
            iconPNG = { null }, scope = scope,
        )
        onMain { pool.guests = GuestManager(nodes, registry, Router(), scope, SystemClock::uptimeMillis, log = {}) }
        val host = "laptop.tailabc123.ts.net"
        // 0: shared, 1: the computer doesn't answer, 2: the owner stopped sharing it.
        val answer = AtomicInteger(0)
        clients.anyStatus = status("Running", peers = """"k1":{"HostName":"laptop","DNSName":"$host.","Online":true,"UserID":1}""")
        clients.respond = { request ->
            when (request.url.encodedPath) {
                "/__ovenlight/claim" -> FetchResponse(200, """{"name":"Sam"}""".toByteArray())
                "/__ovenlight/whoami" -> when (answer.get()) {
                    0 -> FetchResponse(200, """{"role":"guest","user":"Sam","userId":"guest:p-sam"}""".toByteArray())
                    1 -> null
                    else -> FetchResponse(403, headers = mapOf(ConnectorError.header to "not_invited"))
                }
                else -> if (request.method == "HEAD") FetchResponse(200) else null
            }
        }
        val invite = InviteLink.parse(
            URI(
                "ovenlight://join?app=recipes&control=https%3A%2F%2Fcontrolplane.tailscale.com&host=$host&invite=9d8c7b6a5f" +
                    "&key=" + "tskey-auth-" + "kGuest1-NotReal" + "&name=Recipe+Box&owner=Riley&to=Sam&v=1",
            ),
            allowLocalHTTP = false,
        )
        runBlocking(Dispatchers.Main) { pool.guests.accept(invite) }
        waitFor("joined") { onMain { pool.guests.phase(invite) is JoinPhase.Joined } }
        val app = onMain { registry.apps.single() }
        val page = onMain { pool.page(app).apply { testAnswers = { live() } } }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        // Its calls miss and a look can't reach the computer, so the page is failing. Only the calls' look: the live check would swap the page for its copy.
        answer.set(1)
        onMain {
            pool.onScreen = app.id
            page.endLiveCheck()
            pool.called(page.routeKey, Discovery.normalizedHost(app.host), reached = false)
        }
        waitFor("the page failing", 15_000) { onMain { page.calls.value.failing } }
        val live = onMain { page.backLive.value }
        // The owner stops sharing it: the app goes, and the page isn't called live again as it does.
        answer.set(2)
        waitFor("the app goes", 10_000) { onMain { registry.apps.none { it.id == app.id } } }
        Thread.sleep(500)
        assertEquals("live again", live, onMain { page.backLive.value })
    }

    /**
     * The same look while the app's invite is still being claimed leaves the app and its calls
     * failing, rather than counting the computer reached: the claim goes on, and "not invited" is
     * what the computer says until it lands.
     */
    @Test
    fun testALivePagesLookWhileItsInviteIsBeingClaimedKeepsCantReach() {
        val registry = AppRegistry(
            File(temp.root, "guest-apps"), session = { null },
            webData = object : AppRegistry.WebData {
                override fun discard(app: UUID) {}
                override suspend fun clear(store: UUID) {}
                override suspend fun delete(store: UUID) {}
                override suspend fun stores(): List<UUID> = emptyList()
            },
            iconPNG = { null }, scope = scope,
        )
        onMain { pool.guests = GuestManager(nodes, registry, Router(), scope, SystemClock::uptimeMillis, log = {}) }
        val host = "laptop.tailabc123.ts.net"
        // 0: shared, 1: the computer doesn't answer, 2: the owner's computer says not invited.
        val answer = AtomicInteger(0)
        val claimed = AtomicBoolean(true)
        val looks = AtomicInteger(0)
        clients.anyStatus = status("Running", peers = """"k1":{"HostName":"laptop","DNSName":"$host.","Online":true,"UserID":1}""")
        clients.respond = { request ->
            when (request.url.encodedPath) {
                // Once the invite is waiting again, its claim can't land, so it stays pending.
                "/__ovenlight/claim" -> if (claimed.get()) FetchResponse(200, """{"name":"Sam"}""".toByteArray()) else FetchResponse(503)
                "/__ovenlight/whoami" -> when (answer.get()) {
                    0 -> FetchResponse(200, """{"role":"guest","user":"Sam","userId":"guest:p-sam"}""".toByteArray())
                    1 -> null
                    else -> {
                        looks.incrementAndGet()
                        FetchResponse(403, headers = mapOf(ConnectorError.header to "not_invited"))
                    }
                }
                else -> if (request.method == "HEAD") FetchResponse(200) else null
            }
        }
        val invite = InviteLink.parse(
            URI(
                "ovenlight://join?app=recipes&control=https%3A%2F%2Fcontrolplane.tailscale.com&host=$host&invite=9d8c7b6a5f" +
                    "&key=" + "tskey-auth-" + "kGuest1-NotReal" + "&name=Recipe+Box&owner=Riley&to=Sam&v=1",
            ),
            allowLocalHTTP = false,
        )
        runBlocking(Dispatchers.Main) { pool.guests.accept(invite) }
        waitFor("joined") { onMain { pool.guests.phase(invite) is JoinPhase.Joined } }
        val app = onMain { registry.apps.single() }
        // The app's host has a claim pending, as a starter copy's does.
        claimed.set(false)
        onMain { nodes.memberships.update(app.membershipID!!) { it.copy(pendingClaims = listOf(PendingClaim(invite))) } }
        assertTrue(onMain { pool.guests.isClaiming(app) })
        val page = onMain { pool.page(app).apply { testAnswers = { live() } } }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        answer.set(1)
        onMain {
            pool.onScreen = app.id
            page.endLiveCheck()
            pool.called(page.routeKey, Discovery.normalizedHost(app.host), reached = false)
        }
        waitFor("the page failing", 15_000) { onMain { page.calls.value.failing } }
        val live = onMain { page.backLive.value }
        // The computer says not invited: the look runs, and the app and its failing calls stay.
        answer.set(2)
        waitFor("a look", 15_000) { looks.get() >= 1 }
        // Another look follows, as the page goes on looking while its calls fail.
        Thread.sleep(AppLoadGate.quietRetryInterval.inWholeMilliseconds + 500)
        onMain {
            assertTrue("the app stays", registry.apps.any { it.id == app.id })
            assertTrue("calls keep failing", page.calls.value.failing)
            assertEquals("live again", live, page.backLive.value)
        }
        assertTrue("it looked again", looks.get() >= 2)
    }

    /**
     * The chrome's Can't reach alert closes once a call reaches the computer, rather than staying
     * up with a Try again that does nothing.
     */
    @Test
    fun testTheCantReachAlertClosesOnceTheCallsRecover() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val host = Discovery.normalizedHost(app.host)
        val page = open(app, reachable = reachable::get) { live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        reachable.set(false)
        onMain {
            pool.onScreen = app.id
            // Only the calls' look: the live check would swap the page for its copy.
            page.endLiveCheck()
            pool.called(page.routeKey, host, reached = false)
        }
        waitFor("can't reach", 6_000) { onMain { page.calls.value.failing } }
        // The pill's one-time tip would keep the chrome out, with no handle to tap.
        PreferencesStore(context).putBoolean(ChromeController.TIP_CLOSED_KEY, true)
        composeRule.setContent {
            OvenlightTheme { AppChromeHost(OvenlightApp.model, page, app, icon = null, header = Color.White, AppExits({}, { false }, {}), nodeAction = null, covered = false) }
        }
        // The chrome is tucked away: the handle, tapped, brings the pill and its label out.
        composeRule.onNodeWithContentDescription("Show app menu", substring = true).performClick()
        composeRule.onNodeWithContentDescription(ConnectionCopy.cantReachComputer(app.sharedBy)).performClick()
        composeRule.onNodeWithText(ConnectionCopy.cantReach(app.name)).assertIsDisplayed()
        onMain { pool.called(page.routeKey, host, reached = true) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(ConnectionCopy.cantReach(app.name)).assertDoesNotExist()
    }

    /**
     * The look after a call that missed gives the phone's own node time to come up, as the check
     * on a page's return does: a node that isn't up isn't a computer that doesn't answer, and
     * sign-in and approval have their own screens.
     */
    @Test
    fun testALivePagesCallsWaitForItsNodeBeforeSayingItCantReach() {
        val app = recipes()
        val host = Discovery.normalizedHost(app.host)
        val page = open(app) { live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        runBlocking { nodes.owner.stop() }
        onMain {
            pool.onScreen = app.id
            page.endLiveCheck()
            pool.called(page.routeKey, host, reached = false)
            assertNotNull(page.calls.value.missedSince)
        }
        Thread.sleep(5_000)
        assertFalse("a node that isn't up isn't a computer that doesn't answer", onMain { page.calls.value.failing })
        clients.status[Membership.ownerID] = status("NeedsMachineAuth")
        runBlocking { nodes.owner.start() }
        waitFor("approval has its own screen", 6_000) { onMain { page.calls.value == CallWatch() } }
    }

    /**
     * A page off screen, or with Ovenlight away, counts no miss, and one that leaves the screen
     * before a look confirms its miss drops it, so its return doesn't start on a miss from before.
     * One that leaves while it says Can't reach comes back saying nothing until a look, which says
     * it again while the computer is still away, and clears it quietly once the computer answers,
     * since that visit never heard it fail. It has no copy, as on iPhone: an untouched page with one
     * goes to it on return instead ([testALabelledPageBackUntouchedGoesToItsCopyWithNoLabelFirst]).
     */
    @Test
    fun testACallThatMissedAwayFromThePageWaitsForItsReturn() {
        val app = recipesWithNoCopy()
        val reachable = AtomicBoolean(true)
        val host = Discovery.normalizedHost(app.host)
        val page = open(app, reachable = reachable::get) { live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        reachable.set(false)
        try {
            onMain {
                pool.onScreen = app.id
                // Only the calls' look: the live check would probe as well.
                page.endLiveCheck()
                pool.timersPaused = true
                pool.called(page.routeKey, host, reached = false)
                assertEquals("a miss with Ovenlight away", CallWatch(), page.calls.value)
                pool.timersPaused = false
                pool.onScreen = null
                pool.called(page.routeKey, host, reached = false)
                assertEquals("a miss off screen", CallWatch(), page.calls.value)
                pool.onScreen = app.id
                page.endLiveCheck()
                pool.called(page.routeKey, host, reached = false)
                assertNotNull(page.calls.value.missedSince)
                pool.onScreen = null
                assertEquals("the look stopped off screen and kept the miss", CallWatch(), page.calls.value)
                pool.onScreen = app.id
                page.endLiveCheck()
                pool.called(page.routeKey, host, reached = false)
            }
            waitFor("can't reach", 6_000) { onMain { page.calls.value.failing } }
            val back = onMain {
                pool.onScreen = null
                assertFalse("off screen, it still says Can't reach", page.calls.value.failing)
                assertNotNull("off screen, it forgot the computer didn't answer", page.calls.value.missedSince)
                page.backLive.value
            }
            onMain {
                pool.onScreen = app.id
                assertFalse("back on screen before a look", page.calls.value.failing)
            }
            waitFor("the look on return, still missing, says so", 3_000) { onMain { page.calls.value.failing } }
            onMain { pool.onScreen = null }
            reachable.set(true)
            onMain { pool.onScreen = app.id }
            waitFor("the look on return reached the computer", 3_000) { onMain { page.calls.value.missedSince == null } }
            assertEquals("live again, for a failure this visit never heard", back, onMain { page.backLive.value })
        } finally {
            onMain { pool.timersPaused = false }
        }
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
     * Android only: a cookie an app's page sets is on disk once Ovenlight leaves, and once its
     * page goes, rather than on WebView's own delay, so a sign-in outlives the process ending
     * just after it.
     */
    @Test
    fun testAPagesCookiesAreOnDiskOnceOvenlightLeavesOrThePageGoes() {
        val app = recipes()
        fun setCookie(): String {
            val page = open(app) { live() }
            waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
            val name = "signin${UUID.randomUUID().toString().replace("-", "")}"
            evaluate(page.view, "document.cookie = '$name=1; Max-Age=3600; Secure'")
            assertTrue("the page's cookie is set", evaluate(page.view, "document.cookie").orEmpty().contains(name))
            return name
        }
        fun onDisk(name: String) = File(context.dataDir, "app_webview").walk()
            .filter { it.isFile && it.name.startsWith("Cookies") }
            .any { it.readBytes().toString(Charsets.ISO_8859_1).contains(name) }

        val left = setCookie()
        // As MainActivity.onStop does.
        onMain { pool.flushCookies() }
        assertTrue("the cookie was on disk once Ovenlight left", onDisk(left))

        val dropped = setCookie()
        onMain { pool.discard(app.id) }
        assertTrue("the cookie was on disk once its page went", onDisk(dropped))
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
     * Android only: a copy giving way to its computer loses its renderer off screen, with a
     * download under way, before the empty page in its place has finished. Its page loads
     * nothing more, the copy's page included, until the page that replaces it shows.
     */
    @Test
    fun testARendererEndDuringTheCopysLeavingLoadsNothingUnseen() {
        val app = recipes()
        val reachable = AtomicBoolean(false)
        val ended = AtomicBoolean(false)
        val loadsAfter = AtomicInteger(0)
        // Listed offline, so the copy shows at once.
        val page = open(app, online = false, reachable = reachable::get) { request ->
            if (ended.get() && request.isForMainFrame) loadsAfter.incrementAndGet()
            if (copyMade.value != null) null else live()
        }
        onMain { pool.onScreen = app.id }
        waitFor("the copy") { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        val holding = HoldingFinish(onMain { page.view.webViewClient }) { page.copyMade.value != null }
        onMain { page.view.webViewClient = holding }
        holding.armed = true
        reachable.set(true)
        // Try again, so the look starts now.
        onMain { page.reload() }
        waitFor("the copy giving way") { onMain { page.copyMade.value != null && !page.hasLoadedOnce.value } }
        onMain {
            pool.onScreen = null
            page.isDownloading = true
            ended.set(true)
            assertTrue(page.view.webViewRenderProcess!!.terminate())
        }
        waitFor("the renderer gone") { onMain { page.rendererGone } }
        Thread.sleep((AppPage.CLEARING_WAIT + 2.seconds).inWholeMilliseconds)
        assertEquals("pages loaded unseen", 0, loadsAfter.get())
    }

    /**
     * The person stopped a page whose renderer then ends on screen: the page that replaces it
     * takes the stop from the pool, and stays stopped (see [RendererEnds]).
     */
    @Test
    fun testAStoppedPageStaysStoppedThroughItsRenderersEnd() {
        val app = recipes()
        val first = open(app) { live() }
        onMain { pool.onScreen = app.id }
        waitFor("the live page") { onMain { first.hasLoadedOnce.value } }
        onMain {
            first.edges.quietDialogs()
            assertTrue(first.view.webViewRenderProcess!!.terminate())
        }
        waitFor("the page dropped") { onMain { !pool.hasPage(app.id) } }
        // As the app's screen takes the replacement.
        val second = onMain {
            pool.onScreen = null
            pool.page(app).also {
                pool.onScreen = app.id
                it.reopened(fromLauncher = false)
            }
        }
        assertNotSame(first, second)
        assertTrue("still stopped", onMain { second.edges.quiet })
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
        // Try again, so the look starts now. Over a copy it first restarts the node, which hasn't
        // heard the computer since it started, and the look goes through the new one.
        onMain { page.reload() }
        waitFor("the live app at the first look", 20_000) { onMain { page.copyMade.value == null && page.hasLoadedOnce.value } }
        Thread.sleep(1_000)
        assertEquals("reached the computer", emptyList<String>(), reached.toList())
    }

    /**
     * Recipe Box with a copy that turns 30 days old a minute from now, by the clock: long enough
     * to open on a slow run, and then past its age, so the page that replaces its view finds none
     * to open.
     */
    private fun agingRecipes(): Pair<WebApp, Instant> {
        val aged = Instant.now().plusSeconds(60)
        return recipes(fetched = aged.minusMillis(CopyStore.maxAge.inWholeMilliseconds)) to aged
    }

    /** Waits until [aged] has passed, and the second the copy file rounds its time down to. */
    private fun untilAged(aged: Instant) = Thread.sleep(maxOf(0, aged.toEpochMilli() - System.currentTimeMillis()) + 1_000)

    /** The phone's network as Ovenlight reads it, and as the system does. */
    private fun network(): String {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities)
        return "online ${TailnetCore.online.value}, internet ${capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)}, " +
            "validated ${capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}"
    }

    /**
     * An aged copy on screen goes as its page next comes on screen, back from the launcher, and
     * the page that replaces it, with no copy, says it can't reach the computer.
     */
    @Test
    fun testAnAgedCopysPageGivesWayToCantReachAsItComesOnScreen() {
        val (app, aged) = agingRecipes()
        val answers: AppPage.(WebResourceRequest) -> WebResourceResponse? = { if (copyMade.value != null) null else live() }
        // Listed offline, so the copy shows at once.
        val page = open(app, online = false, reachable = { false }, answers = answers)
        onMain { pool.onScreen = app.id }
        waitFor("the copy") { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        untilAged(aged)
        onMain {
            pool.onScreen = null
            pool.onScreen = app.id
        }
        assertFalse("the aged copy's page stayed", onMain { pool.hasPage(app.id) })
        waitFor("the copy gone") { !CopyStore.shared.exists(app.dataStoreID) }
        // As the app's screen takes the replacement.
        val new = onMain {
            pool.onScreen = null
            pool.page(app).also { new ->
                new.testAnswers = { answers(new, it) }
                pool.onScreen = app.id
            }
        }
        assertNotSame(page, new)
        waitFor("Can't Reach", 20_000) { onMain { new.gate.value == AppLoadGate.Unreachable && new.copyMade.value == null } }
    }

    /**
     * A copy's page the pool keeps off screen, as the person went back to the launcher, goes once
     * past its age as Ovenlight comes to the front, and its copy with it. Before its age, it stays.
     */
    @Test
    fun testAPooledCopyOffScreenPastItsAgeGoesWhenOvenlightComesToTheFront() {
        val (app, aged) = agingRecipes()
        // Listed offline, so the copy shows at once.
        val page = open(app, online = false, reachable = { false }) { if (copyMade.value != null) null else live() }
        onMain { pool.onScreen = app.id }
        waitFor("the copy") { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        onMain {
            pool.onScreen = null
            pool.cameToFront()
        }
        assertTrue("the copy's page went before its age", onMain { pool.hasPage(app.id) && KeepWarmSession.isShowing(app.dataStoreID) })
        untilAged(aged)
        onMain { pool.cameToFront() }
        assertFalse("the aged copy's page stayed off screen", onMain { pool.hasPage(app.id) })
        waitFor("the copy gone") { !CopyStore.shared.exists(app.dataStoreID) }
        assertFalse(onMain { KeepWarmSession.isShowing(app.dataStoreID) })
    }

    /**
     * A starter's page the pool keeps off screen, as the person went back to the launcher, goes
     * once past the starter's expiry as it comes on screen again, and the page that replaces it,
     * whose copy doesn't open though it's still there, says it can't reach the computer. On
     * screen as Ovenlight comes back to the front past its expiry, the page keeps it.
     */
    @Test
    fun testAPooledStarterPastItsExpiryGoesWhenBroughtBack() {
        val expires = Instant.now().plusSeconds(3600)
        val app = recipes().copy(starterExpires = expires)
        val answers: AppPage.(WebResourceRequest) -> WebResourceResponse? = { if (copyMade.value != null) null else live() }
        // Listed offline, so the copy shows at once.
        val page = open(app, online = false, reachable = { false }, answers = answers)
        onMain { pool.onScreen = app.id }
        waitFor("the copy") { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        KeepWarmSession.clock = { expires.plusSeconds(1) }
        try {
            onMain { pool.cameToFront() }
            assertTrue("the starter on screen went as Ovenlight came to the front", onMain { pool.hasPage(app.id) && KeepWarmSession.isShowing(app.dataStoreID) })
            // Back to the launcher, then the app again.
            onMain {
                pool.onScreen = null
                pool.onScreen = app.id
            }
            assertFalse("the pooled starter's page stayed past its expiry", onMain { pool.hasPage(app.id) })
            // The network as each check found it, so a failure says whether it dropped.
            var seen = ""
            try {
                // With no network the new page says You're Offline first, so it opens on one.
                waitFor("the phone's network", 60_000) { onMain { seen = network(); TailnetCore.online.value } }
                // As the app's screen takes the replacement.
                val new = onMain {
                    pool.onScreen = null
                    pool.page(app).also { new ->
                        new.testAnswers = { answers(new, it) }
                        pool.onScreen = app.id
                    }
                }
                assertNotSame(page, new)
                waitFor("Can't Reach", 20_000) {
                    onMain {
                        seen = "gate ${new.gate.value}, copy ${new.copyMade.value}, ${network()}"
                        new.gate.value == AppLoadGate.Unreachable && new.copyMade.value == null
                    }
                }
            } catch (e: AssertionError) {
                throw AssertionError("${e.message}: last seen $seen", e)
            }
            assertTrue("the expired starter's copy went", CopyStore.shared.exists(app.dataStoreID))
        } finally {
            KeepWarmSession.clock = Instant::now
        }
    }

    /**
     * A notification tapped onto an app whose pooled page shows an aged copy, or onto its live
     * page, whose load of the tapped page fails into the copy: the page goes as it comes on
     * screen, and the new one holds the tapped page, which it opens from the tapped node once the
     * computer answers.
     */
    @Test
    fun testANotificationTapOntoAnAgedCopyOpensItsPageInTheNewView() {
        for (overLive in listOf(false, true)) {
            val (app, aged) = agingRecipes()
            val plans = "${app.startURL}plans"
            val reachable = AtomicBoolean(overLive)
            val asked = CopyOnWriteArrayList<String?>()
            // Once it can't be reached, the live app's loads go on to the proxy, whose node never
            // comes up: it answers 503 after its 8 seconds.
            val answers: AppPage.(WebResourceRequest) -> WebResourceResponse? = { request ->
                if (copyMade.value != null || !reachable.get()) {
                    null
                } else {
                    if (request.url.path == "/plans") asked += request.requestHeaders.entries.firstOrNull { it.key.equals(AppPage.NODE_HEADER, ignoreCase = true) }?.value
                    live()
                }
            }
            // Listed offline over the copy, so the copy shows at once.
            val page = open(app, online = overLive, reachable = reachable::get, answers = answers)
            onMain { pool.onScreen = app.id }
            if (overLive) {
                waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
                // The check a page coming on screen makes would bring the copy by itself.
                waitFor("the live check's end", 20_000) { onMain { !page.checksStillLive } }
                reachable.set(false)
                onMain { page.open(plans, "n1") }
            }
            waitFor("the copy", 20_000) { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
            onMain { pool.onScreen = null }
            untilAged(aged)
            // As Ovenlight opens a tapped notification: the page, then the app, whose screen then
            // takes the replacement.
            val new = onMain {
                if (!overLive) pool.page(app).open(plans, "n1")
                pool.onScreen = app.id
                pool.onScreen = null
                pool.page(app).also { new ->
                    new.testAnswers = { answers(new, it) }
                    pool.onScreen = app.id
                }
            }
            assertNotSame("the aged copy's page stayed", page, new)
            waitFor("Can't Reach", 20_000) { onMain { new.gate.value == AppLoadGate.Unreachable && new.copyMade.value == null } }
            reachable.set(true)
            onMain { new.reload() }
            waitFor("the tapped page, live, tapped over ${if (overLive) "the live page" else "the copy"}", 30_000) {
                onMain { new.view.url == plans && new.hasLoadedOnce.value }
            }
            assertEquals(listOf("n1"), asked)
            onMain {
                pool.onScreen = null
                pool.discard(app.id)
            }
        }
    }

    /**
     * A notification's page opens in the copy that stands in for its sleeping computer when the
     * copy holds it, tapped before the app opened or over the copy on screen, and the live app
     * picks up there, as on iPhone.
     */
    @Test
    fun testANotificationsPageOpensInTheCopyAndThenLive() {
        val app = recipes(recipeBox + Answer("/plans", headers = mapOf("Content-Type" to "text/html; charset=utf-8"), body = "<h1>Plans</h1>"))
        val plans = "${app.startURL}plans"
        for (tappedFirst in listOf(true, false)) {
            val reachable = AtomicBoolean(false)
            // Listed offline, so the copy shows at once.
            val page = open(app, online = false, reachable = reachable::get) { if (copyMade.value != null) null else live() }
            onMain {
                if (tappedFirst) page.open(plans, "n1")
                pool.onScreen = app.id
            }
            waitFor("the copy") { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
            if (!tappedFirst) {
                assertEquals(app.startURL.toString(), onMain { page.view.url })
                onMain { page.open(plans, "n1") }
                waitFor("the page, in the copy") { onMain { page.view.url == plans && page.hasLoadedOnce.value } }
            }
            assertEquals("tapped first: $tappedFirst", plans, onMain { page.view.url })
            reachable.set(true)
            onMain { page.reload() }
            waitFor("the live app") { onMain { page.copyMade.value == null && page.hasLoadedOnce.value } }
            assertEquals("live, tapped first: $tappedFirst", plans, onMain { page.view.url })
            onMain {
                pool.onScreen = null
                pool.discard(app.id)
            }
        }
    }

    /**
     * A copy the person is touching stays when its computer answers, since going live would clear
     * what they're doing: it goes live at the first probe after their touch is past the window.
     */
    @Test
    fun testCopyWaitsWhileTypingBeforeGoingLive() {
        val app = recipes()
        val reachable = AtomicBoolean(false)
        val liveLoads = AtomicInteger()
        // Listed offline, so the copy shows at once.
        val page = open(app, online = false, reachable = reachable::get) { if (copyMade.value != null) null else live().also { liveLoads.incrementAndGet() } }
        onMain { pool.onScreen = app.id }
        waitFor("the copy") { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        val loads = liveLoads.get()
        val touched = touch(page)
        reachable.set(true)
        // Past two probes, all within the window.
        Thread.sleep(2 * AppLoadGate.quietRetryInterval.inWholeMilliseconds + 1_000)
        assertTrue("still within the touch's window", SystemClock.elapsedRealtime() - touched < AppPage.TOUCH_WINDOW_MILLIS)
        assertNotNull("went live under the person's touch", onMain { page.copyMade.value })
        assertEquals("a live load under the person's touch", loads, liveLoads.get())
        assertFalse("a touch alone offers to go live", onMain { page.offersLive.value })
        waitFor("the live app, once the touch aged", 30_000) { onMain { page.copyMade.value == null && page.hasLoadedOnce.value } }
        assertTrue("went live within the touch's window", SystemClock.elapsedRealtime() - touched >= AppPage.TOUCH_WINDOW_MILLIS)
    }

    /**
     * A copy with text the person typed in its focused field keeps it through Ovenlight's lock:
     * unlocked, it stays while its computer and app answer, probe after probe. Its label doesn't
     * offer to go live under the lock, though the lock came while a probe was out and the probe
     * then answered, since what TalkBack says of the offer names the app. Unlocked, it offers. The
     * page is hosted as the app's screen hosts it, under [LockGate], which takes it out of the
     * window while locked, and the page loses focus.
     */
    @Test
    fun testTextInTheFocusedFieldKeepsTheCopyThroughTheLock() {
        val app = recipes()
        val reachable = AtomicBoolean(false)
        val liveLoads = AtomicInteger()
        // Listed offline, so the copy shows at once.
        val page = open(app, online = false, reachable = reachable::get) { if (copyMade.value != null) null else live().also { liveLoads.incrementAndGet() } }
        val probes = 2 * AppLoadGate.quietRetryInterval.inWholeMilliseconds + 5_000
        underTheLockGate(page, app) {
            waitFor("the copy") { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
            assertEquals("true", evaluate(page.view, typeField("milk")))
            val loads = liveLoads.get()
            // The next probe waits for the test, so the lock comes while it's out.
            val out = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<Unit>()
            onMain {
                val respond = clients.respond!!
                clients.answering = { request ->
                    if (request.url.toString().endsWith(OvenlightManifest.path) && !answer.isCompleted) {
                        out.complete(Unit)
                        answer.await()
                    }
                    respond(request)
                }
            }
            reachable.set(true)
            runBlocking { withTimeout(probes) { out.await() } }

            lockUp()
            assertFalse("the page stayed in its window under the lock", onMain { page.view.isAttachedToWindow })
            val offered = AtomicBoolean(false)
            val watching = CoroutineScope(Dispatchers.Main).launch { page.offersLive.collect { if (it) offered.set(true) } }
            answer.complete(Unit)
            // Past that probe's answer and the wait after it.
            Thread.sleep(AppLoadGate.quietRetryInterval.inWholeMilliseconds + 2_000)
            watching.cancel()
            assertFalse("offered under the lock", offered.get())
            unlock()
            assertTrue("the page isn't back in its window", onMain { page.view.isAttachedToWindow })
            waitFor("the offer, once unlocked", probes) { onMain { page.offersLive.value } }
            // Past two probes more.
            Thread.sleep(2 * AppLoadGate.quietRetryInterval.inWholeMilliseconds + 1_000)
            assertNotNull("the copy went live after the lock", onMain { page.copyMade.value })
            assertEquals("a live load after the lock", loads, liveLoads.get())
            assertEquals("what was typed went", "milk", evaluate(page.view, "document.activeElement?.value ?? ''"))
        }
    }

    private val fingerprint = object : Authenticator {
        override suspend fun authenticate() = Authenticator.Result.Success
    }

    /**
     * Runs [body] with [page] hosted as the app's screen hosts it, under [LockGate], which takes it
     * out of the window while locked, so the page loses focus. Ovenlight starts and ends unlocked.
     */
    private fun underTheLockGate(page: AppPage, app: WebApp, body: () -> Unit) {
        val lock = OvenlightApp.model.lock
        runBlocking { lock.unlock(fingerprint) }
        try {
            composeRule.setContent {
                OvenlightTheme {
                    LockGate(lock, onUnlock = {}) {
                        // As AppHostView has its page on screen.
                        DisposableEffect(page) {
                            pool.onScreen = app.id
                            page.reopened(false)
                            onDispose {
                                if (pool.onScreen == app.id) pool.onScreen = null
                                (page.view.parent as? ViewGroup)?.removeView(page.view)
                                page.detach()
                            }
                        }
                        AndroidView(
                            { context -> page.attach(context); page.view.also { (it.parent as? ViewGroup)?.removeView(it); it.doOnAttach(View::requestFocus) } },
                            Modifier.fillMaxSize(),
                            update = { it.coveredBy(Cover.None) },
                        )
                    }
                }
            }
            body()
        } finally {
            runBlocking { lock.unlock(fingerprint) }
            onMain { locked.value = false }
        }
    }

    /** Ovenlight's lock comes up, and the pool's with it. The test's composition moves only as it waits for idle. */
    private fun lockUp() {
        composeRule.runOnIdle {
            OvenlightApp.model.lock.lock()
            locked.value = true
        }
        composeRule.waitForIdle()
    }

    private fun unlock() {
        runBlocking { OvenlightApp.model.lock.unlock(fingerprint) }
        onMain { locked.value = false }
        composeRule.waitForIdle()
    }

    /**
     * A copy whose page hasn't loaded goes live when its computer answers, under the person's
     * touch all the same: no one has typed into it.
     */
    @Test
    fun testACopyWhosePageHasntLoadedGoesLiveUnderATouch() {
        val app = recipes()
        val reachable = AtomicBoolean(false)
        // The copy's first page gets no answer until the app is live, so it never loads.
        val hold = AtomicBoolean(true)
        val held = CountDownLatch(1)
        // Listed offline, so the copy shows at once.
        val page = open(app, online = false, reachable = reachable::get) { request ->
            when {
                copyMade.value == null -> live()
                request.isForMainFrame && hold.compareAndSet(true, false) -> null.also { held.await(30, TimeUnit.SECONDS) }
                else -> null
            }
        }
        onMain { pool.onScreen = app.id }
        waitFor("the copy") { onMain { page.copyMade.value != null && !hold.get() } }
        val touched = touch(page)
        assertFalse("the copy's page loaded", onMain { page.hasLoadedOnce.value })
        reachable.set(true)
        waitFor("the live app", AppPage.TOUCH_WINDOW_MILLIS) { onMain { page.copyMade.value == null && page.hasLoadedOnce.value } }
        held.countDown()
        assertTrue("went live only once the touch aged", SystemClock.elapsedRealtime() - touched < AppPage.TOUCH_WINDOW_MILLIS)
        onMain {
            pool.onScreen = null
            pool.discard(app.id)
        }
    }

    /** A copy whose page focuses its own empty field, with nobody there, goes live when its computer answers. */
    @Test
    fun testACopyWhosePageFocusesItsOwnFieldGoesLive() {
        val app = recipes()
        val reachable = AtomicBoolean(false)
        val page = open(app, online = false, reachable = reachable::get) { if (copyMade.value != null) null else live() }
        onMain { pool.onScreen = app.id }
        waitFor("the copy") { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        assertEquals("true", evaluate(page.view, focusField("")))
        reachable.set(true)
        waitFor("the live app", 2 * AppLoadGate.quietRetryInterval.inWholeMilliseconds + 5_000) { onMain { page.copyMade.value == null && page.hasLoadedOnce.value } }
    }

    /** A copy whose page fills and focuses its own field, with nobody there, goes live when its computer answers. */
    @Test
    fun testACopyWhosePageFillsAndFocusesItsOwnFieldGoesLive() {
        val app = recipes()
        val reachable = AtomicBoolean(false)
        val page = open(app, online = false, reachable = reachable::get) { if (copyMade.value != null) null else live() }
        onMain { pool.onScreen = app.id }
        waitFor("the copy") { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        assertEquals("true", evaluate(page.view, focusField("Sam")))
        reachable.set(true)
        waitFor("the live app", 2 * AppLoadGate.quietRetryInterval.inWholeMilliseconds + 5_000) { onMain { page.copyMade.value == null && page.hasLoadedOnce.value } }
    }

    /**
     * A copy with text the person typed stays when its computer answers, after they've left the
     * field and their touch has aged, as after Done or a Save tap, and its label offers to go
     * live. The text is still there.
     */
    @Test
    fun testTextTypedThenLeftKeepsTheCopy() {
        val app = recipes()
        val reachable = AtomicBoolean(false)
        val liveLoads = AtomicInteger()
        val page = open(app, online = false, reachable = reachable::get) { if (copyMade.value != null) null else live().also { liveLoads.incrementAndGet() } }
        onMain { pool.onScreen = app.id }
        waitFor("the copy") { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        assertEquals("true", evaluate(page.view, typeField("milk")))
        evaluate(page.view, "document.activeElement.blur()")
        val loads = liveLoads.get()
        reachable.set(true)
        waitFor("the offer", 2 * AppLoadGate.quietRetryInterval.inWholeMilliseconds + 5_000) { onMain { page.offersLive.value } }
        // Past two probes more.
        Thread.sleep(2 * AppLoadGate.quietRetryInterval.inWholeMilliseconds + 1_000)
        assertNotNull("went live over what was typed", onMain { page.copyMade.value })
        assertEquals("a live load over what was typed", loads, liveLoads.get())
        assertTrue(onMain { page.offersLive.value })
        assertEquals("what was typed went", "milk", evaluate(page.view, "document.querySelector('input')?.value ?? ''"))
    }

    /**
     * Keys typed into an editor that cancels their beforeinput and writes the text itself hold the
     * copy. Android only: Chromium sends execCommand no beforeinput, so the hold's table can't pin it.
     * The keys go straight to the view, past the soft keyboard, which on some images composes them
     * instead: the composition has its own test, below.
     */
    @Test
    fun testAndroidOnlyAnEditorThatCancelsBeforeInputHoldsTheCopy() = typedTextHoldsTheCopy(
        "editor.addEventListener('beforeinput', event => { event.preventDefault(); if (event.data) editor.textContent += event.data; })",
    ) { view ->
        val keys = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents("milk".toCharArray())
        onMain { keys.forEach(view::dispatchKeyEvent) }
    }

    /**
     * Text a soft keyboard composes, as one that builds each word in its suggestion strip does,
     * holds the copy: each change comes as a key named Unidentified and an insertCompositionText
     * the page can't cancel. Android only, through the tests' own keyboard ([TestKeyboard]), so it
     * doesn't depend on the keyboard an image ships.
     */
    @Test
    fun testAndroidOnlyComposedTextHoldsTheCopy() = typedTextHoldsTheCopy("") { composeThroughTheTestKeyboard("milk") }

    /**
     * The copy, shown in the test's window with a focused editor that [listen] sets up, holds once
     * [type] writes "milk" in it, though their keys' activation has run out.
     */
    private fun typedTextHoldsTheCopy(listen: String, type: (WebView) -> Unit) {
        val app = recipes()
        val reachable = AtomicBoolean(false)
        val page = open(app, online = false, reachable = reachable::get) { if (copyMade.value != null) null else live() }
        inWindow(page, app)
        waitFor("the copy") { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        // A person types only into a page they see.
        waitFor("the copy shows") { onMain { page.hasDrawn.value } }
        val editor = """(() => {
            const editor = document.createElement('div');
            editor.contentEditable = 'true';
            $listen;
            document.body.append(editor);
            editor.focus();
            return document.activeElement === editor;
        })()"""
        assertEquals("true", evaluate(page.view, editor))
        // WebView takes keys once its window has focus.
        waitFor("a focused window") { onMain { page.view.hasWindowFocus() } }
        type(page.view)
        waitFor("the editor's text") { evaluate(page.view, "document.activeElement.textContent") == "milk" }
        // The keys' activation, which holds the copy by itself, has run out.
        Thread.sleep(6_000)
        reachable.set(true)
        waitFor("the offer", 2 * AppLoadGate.quietRetryInterval.inWholeMilliseconds + 5_000) { onMain { page.offersLive.value } }
        assertNotNull("went live over the editor's text", onMain { page.copyMade.value })
    }

    /**
     * Composes [text] in the field with the focus through [TestKeyboard], chosen as the input method
     * for the time being, and the one before it chosen again after.
     */
    private fun composeThroughTheTestKeyboard(text: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { String(it.readBytes()).trim() }
        // The keyboard's answer to a broadcast: whether it is on Ovenlight's field, and had it composed [text].
        fun ask(text: String?): Int {
            val answered = CountDownLatch(1)
            var answer = TestKeyboard.NOT_THERE
            val intent = Intent(TestKeyboard.ASK).setPackage(instrumentation.context.packageName).apply { text?.let { putExtra(TestKeyboard.TEXT, it) } }
            val result = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    answer = resultCode
                    answered.countDown()
                }
            }
            context.sendOrderedBroadcast(intent, null, result, Handler(Looper.getMainLooper()), TestKeyboard.NOT_THERE, null, null)
            assertTrue("no answer from the test keyboard", answered.await(5, TimeUnit.SECONDS))
            return answer
        }
        val before = shell("settings get secure default_input_method")
        try {
            shell("ime enable ${TestKeyboard.ID}")
            shell("ime set ${TestKeyboard.ID}")
            waitFor("the test keyboard on the field") { ask(null) == TestKeyboard.THERE }
            assertEquals("the test keyboard composed", TestKeyboard.THERE, ask(text))
        } finally {
            if (before.isNotEmpty() && before != "null") shell("ime set $before")
            shell("ime disable ${TestKeyboard.ID}")
        }
    }

    /**
     * A copy held for what the person typed offers to go live: in the handle's tag and the pill,
     * with its hint, said once however many probes it stays, and its dialog asks first. Not now
     * keeps the copy and its text. A change the copy turns down says Not saved, and a tap on the
     * label then still asks first, in the offer's words: the copy's own dialog would go live with
     * no word about what was typed. A probe that can't reach ends the offer and its open dialog,
     * Go live goes live, and once the person empties the field a probe goes live by itself. A copy
     * of an app that was down keeps the offer past its one look, as it keeps the text.
     */
    @Test
    fun testAHeldCopyOffersLive() {
        val app = recipes()
        val reachable = AtomicBoolean(false)
        val liveLoads = AtomicInteger()
        fun opened() = open(app, online = false, reachable = reachable::get) { if (copyMade.value != null) null else live().also { liveLoads.incrementAndGet() } }
        var page by mutableStateOf(opened())
        // The pill's one-time tip would keep the chrome out, with no handle to tap.
        PreferencesStore(context).putBoolean(ChromeController.TIP_CLOSED_KEY, true)
        composeRule.setContent {
            OvenlightTheme { AppChromeHost(OvenlightApp.model, page, app, icon = null, header = Color.White, AppExits({}, { false }, {}), nodeAction = null, covered = false) }
        }
        val probes = 2 * AppLoadGate.quietRetryInterval.inWholeMilliseconds + 5_000
        fun typedAndHeld() {
            onMain { pool.onScreen = app.id }
            waitFor("the copy") { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
            assertEquals("true", evaluate(page.view, typeField("milk")))
            evaluate(page.view, "document.activeElement.blur()")
            reachable.set(true)
            waitFor("the offer", probes) { onMain { page.offersLive.value } }
        }
        val said = SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf(ConnectionCopy.canGoLiveSaid(app.name)))
        fun saying() = composeRule.onAllNodes(said).fetchSemanticsNodes().isNotEmpty()
        val dialog = composeRule.onNodeWithText(ConnectionCopy.goLiveTitle)
        val handle = composeRule.onNodeWithContentDescription("${ConnectionCopy.goLive}. ", substring = true)
        fun pillShown() = composeRule.onAllNodesWithContentDescription(ConnectionCopy.canGoLive(app.name)).fetchSemanticsNodes().isNotEmpty()
        fun openDialog() {
            // The handle says Go live, and brings the pill out with the label in full.
            if (!pillShown()) handle.performClick()
            composeRule.onNodeWithContentDescription(ConnectionCopy.canGoLive(app.name))
                .assert(SemanticsMatcher("the hint") { it.config.getOrNull(SemanticsActions.OnClick)?.label == ConnectionCopy.aboutGoLive })
                .performClick()
            dialog.assertIsDisplayed()
            composeRule.onNodeWithText(ConnectionCopy.goLiveDetail(app.name)).assertIsDisplayed()
        }

        typedAndHeld()
        composeRule.waitUntil(5_000) { saying() }
        // The announcer's 5 seconds run on the test's clock.
        composeRule.mainClock.advanceTimeBy(6_000)
        assertFalse("still said", saying())
        Thread.sleep(2 * AppLoadGate.quietRetryInterval.inWholeMilliseconds)
        composeRule.waitForIdle()
        assertFalse("said again on a later probe", saying())
        val loads = liveLoads.get()

        openDialog()
        composeRule.onNodeWithText(context.getString(R.string.not_now)).performClick()
        dialog.assertDoesNotExist()
        Thread.sleep(AppLoadGate.quietRetryInterval.inWholeMilliseconds + 1_000)
        assertNotNull("Not now went live", onMain { page.copyMade.value })
        assertEquals("what was typed went", "milk", evaluate(page.view, "document.querySelector('input')?.value ?? ''"))

        // Typed again just now, so the save after it says Not saved.
        evaluate(page.view, "(f => { f.focus(); document.execCommand('insertText', false, ' and eggs'); f.blur(); })(document.querySelector('input'))")
        val refused = onMain { page.refusedWrites.value }
        evaluate(page.view, "fetch('/api/recipes', { method: 'POST', body: '{}' }); 0")
        waitFor("the copy turns the save down") { onMain { page.refusedWrites.value } > refused }
        composeRule.waitForIdle()
        // Not saved's moment runs on the test's clock, which moves only by frames from here.
        val notSavedTag = composeRule.onNodeWithContentDescription("${ConnectionCopy.notSavedTag}. ", substring = true)
        // The button, not what TalkBack hears of it.
        val notSaved = hasContentDescription(ConnectionCopy.notSaved) and hasClickAction()
        if (composeRule.onAllNodes(notSaved).fetchSemanticsNodes().isEmpty()) notSavedTag.performClick()
        composeRule.onNode(notSaved)
            .assert(SemanticsMatcher("the hint") { it.config.getOrNull(SemanticsActions.OnClick)?.label == ConnectionCopy.aboutGoLive })
            .performClick()
        dialog.assertIsDisplayed()
        composeRule.onNodeWithText(ConnectionCopy.goLiveDetail(app.name)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.not_now)).performClick()
        dialog.assertDoesNotExist()
        composeRule.mainClock.advanceTimeBy(4_000)
        composeRule.waitForIdle()
        assertNotNull("Not now went live", onMain { page.copyMade.value })

        // The computer goes again with the dialog open.
        openDialog()
        reachable.set(false)
        waitFor("the offer ends", probes) { onMain { !page.offersLive.value } }
        composeRule.waitForIdle()
        dialog.assertDoesNotExist()
        assertFalse("the label still offers", pillShown())
        handle.assertDoesNotExist()

        reachable.set(true)
        waitFor("the offer again", probes) { onMain { page.offersLive.value } }
        assertEquals("a live load over what was typed", loads, liveLoads.get())
        openDialog()
        composeRule.onNode(hasText(ConnectionCopy.goLive) and hasAnyAncestor(isDialog())).performClick()
        waitFor("the live app") { onMain { page.copyMade.value == null && page.hasLoadedOnce.value } }
        assertFalse(onMain { page.offersLive.value })

        // Typed again in a copy opened again, then emptied.
        onMain {
            pool.onScreen = null
            pool.discard(app.id)
        }
        reachable.set(false)
        val again = opened()
        composeRule.runOnIdle { page = again }
        typedAndHeld()
        evaluate(page.view, "(f => { f.focus(); document.execCommand('selectAll'); document.execCommand('delete'); })(document.querySelector('input'))")
        waitFor("the live app, once the field was emptied", probes) { onMain { page.copyMade.value == null && page.hasLoadedOnce.value } }

        // A copy shown because the app was down looks once, for as long as Try again does.
        onMain {
            pool.onScreen = null
            pool.discard(app.id)
        }
        val appIsUp = AtomicBoolean(false)
        val down = open(app, reachable = reachable::get, appIsUp = appIsUp::get) {
            when {
                copyMade.value != null -> null
                appIsUp.get() -> live()
                else -> appDown()
            }
        }
        composeRule.runOnIdle { page = down }
        waitFor("the down app's copy", 30_000) { onMain { down.copyMade.value != null && !down.copyLooksForLive && down.hasLoadedOnce.value } }
        onMain { pool.onScreen = app.id }
        val looking = SystemClock.elapsedRealtime()
        assertEquals("true", evaluate(down.view, typeField("milk")))
        evaluate(down.view, "document.activeElement.blur()")
        appIsUp.set(true)
        waitFor("the offer over the down app's copy", probes) { onMain { down.offersLive.value } }
        // Past the look's end.
        Thread.sleep(maxOf(0, looking + KeepWarm.lookAgain.inWholeMilliseconds + AppLoadGate.quietRetryInterval.inWholeMilliseconds + 2_000 - SystemClock.elapsedRealtime()))
        assertNotNull("went live after the look", onMain { down.copyMade.value })
        assertTrue("the offer ended with the look", onMain { down.offersLive.value })
        onMain { pool.onScreen = null }
        assertFalse("the offer stayed after the page left the screen", onMain { down.offersLive.value })
    }

    /** A script that adds a text field holding [text] to the page and focuses it, answering whether it has focus. */
    private fun focusField(text: String) =
        "(() => { const field = document.createElement('input'); field.value = ${JSONObject.quote(text)}; document.body.append(field); field.focus(); return document.activeElement === field; })()"

    /** A script that adds an empty text field to the page and types [text] in it, as a trusted edit, answering whether it holds the text. */
    private fun typeField(text: String) =
        "(() => { const field = document.createElement('input'); document.body.append(field); field.focus(); document.execCommand('insertText', false, ${JSONObject.quote(text)}); return field.value === ${JSONObject.quote(text)}; })()"

    /** [page] in the test's window, as the app's screen hosts it and focused, so it takes keys. */
    private fun inWindow(page: AppPage, app: WebApp) {
        composeRule.setContent {
            DisposableEffect(page) {
                pool.onScreen = app.id
                onDispose {
                    if (pool.onScreen == app.id) pool.onScreen = null
                    (page.view.parent as? ViewGroup)?.removeView(page.view)
                    page.detach()
                }
            }
            AndroidView(
                { context -> page.attach(context); page.view.also { (it.parent as? ViewGroup)?.removeView(it); it.doOnAttach(View::requestFocus) } },
                Modifier.fillMaxSize(),
                update = { it.coveredBy(Cover.None) },
            )
        }
        waitFor("the page in the window") { onMain { page.view.hasFocus() } }
    }

    /** Try again over a copy the person is using goes live at once: they asked for it. */
    @Test
    fun testTryAgainGoesLiveWhileTyping() {
        val app = recipes()
        val reachable = AtomicBoolean(false)
        val page = open(app, online = false, reachable = reachable::get) { if (copyMade.value != null) null else live() }
        onMain { pool.onScreen = app.id }
        waitFor("the copy") { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        val touched = touch(page)
        reachable.set(true)
        onMain { page.reload() }
        waitFor("the live app", AppPage.TOUCH_WINDOW_MILLIS) { onMain { page.copyMade.value == null && page.hasLoadedOnce.value } }
        assertTrue("went live only once the touch aged", SystemClock.elapsedRealtime() - touched < AppPage.TOUCH_WINDOW_MILLIS)
    }

    /** A touch on [page] that taps nothing, and the elapsed realtime it came at. */
    private fun touch(page: AppPage): Long = onMain {
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL)) {
            val touch = MotionEvent.obtain(now, now, action, 10f, 10f, 0)
            page.view.dispatchTouchEvent(touch)
            touch.recycle()
        }
        page.view.lastTouch!!
    }

    /**
     * Live again comes only where the copy's label could have shown: a copy left before its page
     * loads adds none, and one left after it loads adds one.
     */
    @Test
    fun testLiveAgainComesOnlyAfterACopyThatShowed() {
        val app = recipes()
        for (shown in listOf(false, true)) {
            val reachable = AtomicBoolean(false)
            // The copy's first page gets no answer until the computer is back, so it never loads.
            val hold = AtomicBoolean(!shown)
            val held = CountDownLatch(1)
            // Listed offline, so the copy shows at once.
            val page = open(app, online = false, reachable = reachable::get) { request ->
                when {
                    copyMade.value == null -> live()
                    request.isForMainFrame && hold.compareAndSet(true, false) -> null.also { held.await(30, TimeUnit.SECONDS) }
                    else -> null
                }
            }
            onMain { pool.onScreen = app.id }
            waitFor("the copy") { onMain { page.copyMade.value != null && if (shown) page.hasLoadedOnce.value else !hold.get() } }
            assertEquals(shown, onMain { page.hasLoadedOnce.value })
            val back = onMain { page.backLive.value }
            reachable.set(true)
            onMain { page.reload() }
            waitFor("the live app", 20_000) { onMain { page.copyMade.value == null && page.hasLoadedOnce.value } }
            held.countDown()
            assertEquals(if (shown) "no Live again after a copy that showed" else "Live again after a copy that never showed", back + if (shown) 1 else 0, onMain { page.backLive.value })
            onMain {
                pool.onScreen = null
                pool.discard(app.id)
            }
        }
    }

    /**
     * Android only: Live again after a renderer's end comes only where the copy could have shown.
     * The renderer goes while the copy's page is loading, or after it loaded, and the page that
     * replaces its own has no copy to open, so it goes live: Live again only after the copy that loaded.
     */
    @Test
    fun testLiveAgainNeedsACopyTheRendererLetShow() {
        val app = recipes()
        for (shown in listOf(false, true)) {
            if (!CopyStore.shared.exists(app.dataStoreID)) saveCopy(recipeBox, CopyStore.shared, app.dataStoreID)
            val reachable = AtomicBoolean(false)
            // The copy's first page gets no answer until the renderer has gone, so it never loads.
            val hold = AtomicBoolean(!shown)
            val held = CountDownLatch(1)
            val answers: AppPage.(WebResourceRequest) -> WebResourceResponse? = { request ->
                when {
                    copyMade.value == null -> live()
                    request.isForMainFrame && hold.compareAndSet(true, false) -> null.also { held.await(30, TimeUnit.SECONDS) }
                    else -> null
                }
            }
            // Listed offline, so the copy shows at once.
            val first = open(app, online = false, reachable = reachable::get, answers = answers)
            onMain { pool.onScreen = app.id }
            waitFor("the copy") { onMain { first.copyMade.value != null && if (shown) first.hasLoadedOnce.value else !hold.get() } }
            assertEquals(shown, onMain { first.hasLoadedOnce.value })
            // The next page's copy doesn't open, and the computer answers.
            CopyStore.shared.remove(app.dataStoreID)
            reachable.set(true)
            // The copy's page is held, so its renderer may still be starting, and terminate() does
            // nothing to one that hasn't started: ask until it ends, or until the pool has seen it go.
            waitFor("the copy's renderer to start and end", 10_000) {
                onMain { !pool.hasPage(app.id) || first.view.webViewRenderProcess?.terminate() == true }
            }
            waitFor("the page dropped") { onMain { !pool.hasPage(app.id) } }
            // As the app's screen takes the replacement.
            val second = onMain {
                pool.onScreen = null
                pool.page(app).apply { testAnswers = { answers(this, it) } }.also { pool.onScreen = app.id }
            }
            waitFor("the live app", 30_000) { onMain { second.copyMade.value == null && second.hasLoadedOnce.value } }
            held.countDown()
            assertEquals(if (shown) "Live again after a copy that loaded" else "no Live again after a copy that never loaded", if (shown) 1 else 0, onMain { second.backLive.value })
            onMain {
                pool.onScreen = null
                pool.discard(app.id)
            }
        }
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
     * A notification's tap over the copy, which holds its page: the copy shows the page, and once
     * the app is live it picks up there from the tapped node alone. The copy's page doesn't end
     * the tap.
     */
    @Test
    fun testATapOverACopyNamesItsNodeOnceLive() {
        val app = recipes(recipeBox + Answer("/plans", headers = mapOf("Content-Type" to "text/html; charset=utf-8"), body = "<h1>Plans</h1>"))
        val reachable = AtomicBoolean(true)
        val named = CopyOnWriteArrayList<String?>()
        val page = open(app, reachable = reachable::get) { request ->
            if (copyMade.value != null) return@open null
            if (request.url.path == "/plans") named += request.requestHeaders.entries.firstOrNull { it.key.equals(AppPage.NODE_HEADER, ignoreCase = true) }?.value
            live()
        }
        onMain { pool.onScreen = app.id }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        reachable.set(false)
        onMain { page.reload() }
        waitFor("the copy", 20_000) { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        val plans = "${app.startURL}plans"
        onMain { page.open(plans, "n1") }
        waitFor("the copy's page") { onMain { page.view.url == plans && page.view.progress == 100 } }
        reachable.set(true)
        onMain { page.reload() }
        waitFor("the live page", 20_000) { named.isNotEmpty() }
        assertEquals(listOf<String?>("n1"), named.toList())
    }

    /**
     * A notification's page opened over a live page whose computer has gone: the load that fails
     * shows the copy, or the Can't Reach screen with no copy, never WebView's error page. Off
     * screen, the page looks for nothing by itself (testALiveCheckEndsOffScreen), so only the
     * failed load can bring either.
     */
    @Test
    fun testANotificationOverALivePageWhoseComputerWentShowsTheCopyOrCantReach() {
        for (withCopy in listOf(true, false)) {
            val app = recipes()
            if (!withCopy) CopyStore.shared.remove(app.dataStoreID)
            val reachable = AtomicBoolean(true)
            // Once it can't be reached, the live app's loads go on to the proxy, whose node never
            // comes up: it answers 503 after its 8 seconds.
            val page = open(app, reachable = reachable::get) { if (copyMade.value == null && reachable.get()) live() else null }
            waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
            reachable.set(false)
            onMain { page.open("${app.startURL}plans", "n1") }
            if (withCopy) {
                waitFor("the copy", 20_000) { onMain { page.copyMade.value != null } }
            } else {
                waitFor("Can't Reach", 20_000) { onMain { page.gate.value == AppLoadGate.Unreachable && !page.hasLoadedOnce.value } }
            }
            onMain { pool.discard(app.id) }
        }
    }

    /**
     * Android only: WebView puts its error page where the page was, where iOS keeps the page. A
     * load the live page starts itself, as a script's redirect or reload does, that can't reach
     * its computer shows the copy where it was going, or the Can't Reach screen with no copy and
     * no alert, and the live app picks up there once the computer is back.
     */
    @Test
    fun testAPagesOwnLoadThatCantReachTheComputerShowsTheCopyOrCantReach() {
        for (withCopy in listOf(true, false)) {
            val app = recipes(recipeBox + Answer("/plans", headers = mapOf("Content-Type" to "text/html; charset=utf-8"), body = "<h1>Plans</h1>"))
            if (!withCopy) CopyStore.shared.remove(app.dataStoreID)
            val reachable = AtomicBoolean(true)
            // Once it can't be reached, the live app's loads go on to the proxy, whose node never
            // comes up: it answers 503 after its 8 seconds.
            val page = open(app, reachable = reachable::get) { if (copyMade.value == null && reachable.get()) live() else null }
            onMain { pool.onScreen = app.id }
            waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
            // The check a page coming on screen makes would bring the copy by itself.
            waitFor("the live check's end", 20_000) { onMain { !page.checksStillLive } }
            reachable.set(false)
            onMain { page.view.evaluateJavascript("location.href = '/plans'", null) }
            val plans = "${app.startURL}plans"
            if (withCopy) {
                waitFor("the copy, at the page", 20_000) { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
                assertEquals(plans, onMain { page.view.url })
            } else {
                waitFor("Can't Reach", 20_000) { onMain { page.gate.value == AppLoadGate.Unreachable && !page.hasLoadedOnce.value } }
                assertFalse("an alert for a load the person didn't start", onMain { page.cantReachAlert.value })
                reachable.set(true)
                waitFor("the live app, by itself", 20_000) { onMain { page.hasLoadedOnce.value } }
                assertEquals(plans, onMain { page.view.url })
            }
            onMain {
                pool.onScreen = null
                pool.discard(app.id)
            }
        }
    }

    /**
     * The live page at [path] of an app with no copy, on screen past its live check. Asked for
     * at [path], by GET or POST, the app answers with a form posting back there, `#again`, and
     * one posting to /delete, `#gone`. [loads] counts that page's loads.
     */
    private fun formPage(path: String, loads: AtomicInteger = AtomicInteger()): LiveNotes {
        val app = recipes()
        CopyStore.shared.remove(app.dataStoreID)
        val reachable = AtomicBoolean(true)
        // Once it can't be reached, the live app's loads go on to the proxy, whose node never
        // comes up: it answers 503 after its 8 seconds.
        val page = open(app, reachable = reachable::get) { request ->
            when {
                !reachable.get() -> null
                request.url.path == path -> WebResourceResponse(
                    "text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"),
                    ("<!doctype html><title>Form</title><form id='again' method='post'><button>Save</button></form>" +
                        "<form id='gone' method='post' action='/delete'><button>Delete</button></form>").byteInputStream(),
                ).also { loads.incrementAndGet() }
                else -> live()
            }
        }
        onMain { pool.onScreen = app.id }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        waitFor("the live check's end", 20_000) { onMain { !page.checksStillLive } }
        return LiveNotes(app, page, reachable)
    }

    /**
     * Sends `#gone` with the computer away, then brings the computer back once Can't Reach shows,
     * and waits for the live app, with no error.
     */
    private fun formLostAndBack(form: LiveNotes) {
        val page = form.page
        waitFor("the form") { evaluate(page.view, "document.title") == "Form" }
        form.reachable.set(false)
        evaluate(page.view, "document.getElementById('gone').submit()")
        waitFor("Can't Reach", 20_000) { onMain { page.gate.value == AppLoadGate.Unreachable && !page.hasLoadedOnce.value } }
        form.reachable.set(true)
        waitFor("the live app, by itself", 20_000) { onMain { page.hasLoadedOnce.value || page.loadError.value != null } }
        assertNull(onMain { page.loadError.value })
    }

    /**
     * Android only: a share the app answered with a page of its own, whose form then couldn't
     * reach the computer. The live app picks up at its start page, never at the share's address,
     * which would send the share again.
     */
    @Test
    fun testAFormOnAShareThatCantReachTheComputerNeverSendsTheShareAgain() {
        val shares = AtomicInteger()
        val form = formPage("/share", shares)
        onMain { form.page.share(shareTo(form.app)) }
        formLostAndBack(form)
        assertEquals(form.app.startURL.toString(), onMain { form.page.view.url })
        assertEquals("the share went again", 1, shares.get())
        onMain {
            pool.onScreen = null
            pool.discard(form.app.id)
        }
    }

    /**
     * Android only: WebView keeps a failed load's error page in history, and a form's POST answer
     * can sit below it, which Back would only load from the cache that never kept it. The page
     * that comes back holds the history alone, as a page opened fresh does, after a plain page
     * and after one that first posted its own form.
     */
    @Test
    fun testBackAfterALostLoadNeverLandsOnItsErrorPage() {
        for (postedFirst in listOf(false, true)) {
            val form = formPage("/notes")
            val page = form.page
            val notes = "${form.app.startURL}notes"
            onMain { page.view.loadUrl(notes) }
            waitFor("the live notes page") { onMain { page.hasLoadedOnce.value } && evaluate(page.view, "document.title") == "Form" }
            if (postedFirst) {
                evaluate(page.view, "window.kept = 'yes'")
                evaluate(page.view, "document.getElementById('again').submit()")
                waitFor("the form's answer") { onMain { page.hasLoadedOnce.value } && evaluate(page.view, "String(window.kept)") != "yes" }
            }
            formLostAndBack(form)
            assertEquals("posted first: $postedFirst", notes, onMain { page.view.url })
            val history = onMain { page.view.copyBackForwardList().let { list -> (0 until list.size).map { list.getItemAtIndex(it).url } } }
            assertEquals("posted first: $postedFirst", listOf(notes), history)
            onMain {
                pool.onScreen = null
                pool.discard(form.app.id)
            }
        }
    }

    /**
     * Android only: a page that sends a form soon after it opens, which can't reach the computer
     * each time, comes back after its first two losses and settles on Can't Reach after the third,
     * with no copy to show, its loads stopped: the cap on loads lost one after another. A lost
     * load goes back to the last page whose GET finished, so that page sends the form, a moment
     * after it has loaded, so it counts as on screen.
     */
    @Test
    fun testAPageThatLosesItsLoadAgainAndAgainSettlesOnCantReach() {
        val app = recipes()
        CopyStore.shared.remove(app.dataStoreID)
        val sending = AtomicBoolean(false)
        val loads = AtomicInteger()
        // The form's POST goes on to the proxy, whose node never comes up: it answers 503 after its 8 seconds.
        val page = open(app) { request ->
            when {
                request.url.path == "/" && sending.get() -> WebResourceResponse(
                    "text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"),
                    ("<!doctype html><title>Form</title><form id='gone' method='post' action='/delete'></form>" +
                        "<script>addEventListener('load', () => setTimeout(() => document.getElementById('gone').submit(), 2000))</script>").byteInputStream(),
                ).also { loads.incrementAndGet() }
                request.url.path == "/delete" -> null
                else -> live()
            }
        }
        onMain { pool.onScreen = app.id }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        waitFor("the live check's end", 20_000) { onMain { !page.checksStillLive } }
        sending.set(true)
        onMain { page.view.loadUrl(app.startURL.toString()) }
        waitFor("Can't Reach after the third loss", 90_000) { onMain { page.loadError.value != null } }
        assertEquals("the page and its two returns", 3, loads.get())
        Thread.sleep(6_000)
        assertEquals("loads went on", 3, loads.get())
        assertFalse("the page came back", onMain { page.hasLoadedOnce.value })
        onMain {
            pool.onScreen = null
            pool.discard(app.id)
        }
    }

    /**
     * The gate reached the computer, and the page's load and both tries after it couldn't
     * connect, with no copy to show: the page couldn't load. Not that the computer may be
     * asleep, which the gate has just found it isn't. The probe goes through the node, and the
     * page through a proxy where nothing listens.
     */
    @Test
    fun testAPageThatWontLoadFromAComputerThatAnswersSaysThePageCouldntLoad() {
        val app = recipes()
        CopyStore.shared.remove(app.dataStoreID)
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        useProxy("http://127.0.0.1:$closed")
        try {
            val page = open(app) { null }
            waitFor("the page's word", 60_000) { onMain { page.loadError.value != null } }
            assertNull(onMain { page.copyMade.value })
            assertEquals(ConnectionCopy.pageFailed, onMain { page.loadError.value })
            onMain { pool.discard(app.id) }
        } finally {
            useProxy("http://${TailnetCore.proxyAddress}")
        }
    }

    /**
     * A form the person submitted couldn't reach the computer, as a link they tapped: the copy
     * opens over the live page. WebView asks nothing of the app for a POST, so no tap is told
     * apart: any load of the app's own page that fails goes the same way.
     */
    @Test
    fun testASubmittedFormThatCantReachTheComputerOpensTheCopy() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val page = open(app, reachable = reachable::get) { request ->
            when {
                copyMade.value != null || !reachable.get() -> null
                request.url.path == "/notes" -> WebResourceResponse(
                    "text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"),
                    "<!doctype html><title>Notes</title><form method='post' action='/notes'><button style='position:fixed;inset:0;font-size:40px'>Save</button></form>".byteInputStream(),
                )
                else -> live()
            }
        }
        composeRule.setContent { AndroidView({ page.view }, Modifier.fillMaxSize()) }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        onMain { page.view.loadUrl("${app.startURL}notes") }
        waitFor("the live notes page") { onMain { page.hasLoadedOnce.value } && evaluate(page.view, "document.title") == "Notes" }
        reachable.set(false)
        tap(
            onMain {
                val at = IntArray(2).also(page.view::getLocationOnScreen)
                (at[0] + page.view.width / 2f) to (at[1] + page.view.height / 2f)
            },
        )
        waitFor("the copy", 20_000) { onMain { page.copyMade.value != null } }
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
        waitFor("the check's probes", 20_000) { onMain { !page.checksStillLive } }
        assertNull("gave way to the copy under the person's touch", onMain { page.copyMade.value })
        assertTrue("the touched page didn't say it can't reach its computer", onMain { page.calls.value.failing })
        assertEquals("the label changed the page", "Live", evaluate(page.view, "document.body.innerText"))
        onMain { page.appeared() }
        waitFor("the copy, at the next return", 20_000) { onMain { page.copyMade.value != null } }
    }

    /**
     * A live page whose computer goes keeps its place as it comes back on screen while text the
     * person typed is still in it, focus kept or not. Once they've emptied the field, the next
     * return gives way to the copy, though the field still has focus.
     */
    @Test
    fun testALivePageTypedInStaysWhenItsComputerGoes() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val page = open(app, reachable = reachable::get) { if (copyMade.value != null) null else live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        assertEquals("true", evaluate(page.view, typeField("milk")))
        evaluate(page.view, "document.activeElement.blur()")
        reachable.set(false)
        onMain { page.appeared() }
        waitFor("the check's probes", 20_000) { onMain { !page.checksStillLive } }
        assertNull("gave way to the copy over what was typed", onMain { page.copyMade.value })
        evaluate(page.view, "(f => { f.focus(); document.execCommand('selectAll'); document.execCommand('delete'); })(document.querySelector('input'))")
        onMain { page.appeared() }
        waitFor("the copy, at the next return", 20_000) { onMain { page.copyMade.value != null } }
    }

    /**
     * A change the copy turns down just after the person typed says Not saved, though they've
     * emptied the field as a send does, and so does one just after a key that edits nothing. Long
     * after either, it passes without a word. The rest of the rule is testNotSavedFollowsItsTable's.
     */
    @Test
    fun testAWriteRightAfterTypingSaysNotSaved() {
        val app = recipes()
        val page = open(app, online = false, reachable = { false }) { null }
        inWindow(page, app)
        waitFor("the copy") { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        // A save the copy turns down, and whether it said Not saved, which it decides once the page has its answer.
        fun saveSaysNotSaved(): Boolean {
            val before = onMain { page.refusedWrites.value }
            evaluate(page.view, "window.saved = undefined; fetch('/api/recipes', { method: 'POST', body: '{}' }).then(r => window.saved = r.status, () => window.saved = 'failed'); 0")
            waitFor("the copy's answer") { evaluate(page.view, "String(window.saved)") != "undefined" }
            Thread.sleep(1_000)
            return onMain { page.refusedWrites.value } > before
        }
        assertEquals("true", evaluate(page.view, typeField("milk")))
        evaluate(page.view, "document.execCommand('selectAll'); document.execCommand('delete'); 0")
        assertTrue("just after they typed and emptied the field", saveSaysNotSaved())
        Thread.sleep(AppPage.TOUCH_WINDOW_MILLIS + 1_000)
        assertFalse("long after it", saveSaysNotSaved())
        // Enter in a field that takes one line, which edits nothing.
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_ENTER)
        // The key's activation, which says Not saved by itself, has run out.
        Thread.sleep(6_000)
        assertTrue("within 10 seconds of their key", saveSaysNotSaved())
    }

    /**
     * A live page back on screen whose computer goes gives way after two probes, the second after
     * 5 seconds, when nothing is known of its computer, and after one when it missed a moment
     * ago. Each probe takes 3 seconds to miss, as one through a frozen computer's path does: two
     * end about 8 seconds after the return, where the old 10 seconds of probes ended after 12 or
     * more, and one about 4 seconds after it.
     */
    @Test
    fun testALivePageGivesWayAfterFewerMisses() {
        for (known in listOf(false, true)) {
            // A miss from the round before is long past.
            clockAhead.addAndGet(MembershipNode.MISSED_LATELY_MILLIS + 1_000)
            val app = recipes()
            val reachable = AtomicBoolean(true)
            val page = open(app, reachable = reachable::get) { if (copyMade.value != null) null else live() }
            waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
            onMain {
                val answer = clients.respond!!
                clients.answering = { request ->
                    if (reachable.get()) {
                        answer(request)
                    } else {
                        delay(3_000)
                        null
                    }
                }
            }
            reachable.set(false)
            if (known) assertEquals(Reach.Unreachable, runBlocking(Dispatchers.Main) { nodes.owner.canReach(app) })
            assertEquals(known, onMain { nodes.owner.missedLately(app.host) })
            val back = SystemClock.elapsedRealtime()
            onMain { page.appeared() }
            waitFor("the copy", 20_000) { onMain { page.copyMade.value != null } }
            val took = SystemClock.elapsedRealtime() - back
            if (known) {
                assertTrue("one probe, took $took ms", took < 6_500)
            } else {
                assertTrue("two probes, took $took ms", took in 6_500 until 11_000)
            }
            onMain {
                clients.answering = null
                pool.discard(app.id)
            }
        }
    }

    /**
     * A live page back on screen whose computer its network lists offline gets one probe, as one
     * that missed a moment ago does: the listing may be from before the computer came back, so the
     * page gives way only once the probe misses, and stays when it answers. One carrying a share
     * probes for the gate's 10 seconds all the same. Each probe takes 3 seconds to miss, as in
     * [testALivePageGivesWayAfterFewerMisses].
     */
    @Test
    fun testALivePageWhoseComputerIsListedOfflineGetsOneProbe() {
        for ((answering, sharing) in listOf(false to false, true to false, false to true)) {
            // A miss from the round before is long past.
            clockAhead.addAndGet(MembershipNode.MISSED_LATELY_MILLIS + 1_000)
            val app = recipes()
            val reachable = AtomicBoolean(true)
            // The share's load gets no answer until the round ends, so the share stays on its way.
            val held = CountDownLatch(1)
            val page = open(app, reachable = reachable::get) { request ->
                when {
                    copyMade.value != null -> null
                    request.url.path == "/share" -> null.also { held.await(30, TimeUnit.SECONDS) }
                    else -> live()
                }
            }
            // Not a copy's page, which the gate shows while its first probe misses, taking about
            // 15 seconds, and leaves once the next one answers.
            waitFor("the live page", 30_000) { onMain { page.hasLoadedOnce.value && page.copyMade.value == null } }
            val probes = AtomicInteger()
            onMain {
                val answer = clients.respond!!
                clients.answering = { request ->
                    if (request.url.toString() == "${app.startURL}.well-known/ovenlight.json" && page.copyMade.value == null) probes.incrementAndGet()
                    if (reachable.get()) {
                        answer(request)
                    } else {
                        delay(3_000)
                        null
                    }
                }
                clients.status[Membership.ownerID] = status(
                    "Running", self = """"Self":{"HostName":"phone","DNSName":"phone.tailabc123.ts.net.","Online":true,"UserID":1},""",
                    peers = """"k1":{"HostName":"laptop","DNSName":"laptop.tailabc123.ts.net.","Online":false,"UserID":1}""",
                )
                if (sharing) page.share(shareTo(app))
            }
            assertEquals(sharing, onMain { page.pendingShare != null })
            reachable.set(answering)
            waitFor("the laptop listed offline") { onMain { nodes.owner.isListedOffline(app.host) } }
            assertFalse(onMain { nodes.owner.missedLately(app.host) })
            probes.set(0)
            val back = SystemClock.elapsedRealtime()
            onMain { page.appeared() }
            assertTrue("no check", onMain { page.checksStillLive })
            waitFor("the check", 20_000) { onMain { !page.checksStillLive } }
            val took = SystemClock.elapsedRealtime() - back
            when {
                answering -> assertNull("gave way to its copy though its computer answered", onMain { page.copyMade.value })
                sharing -> {
                    waitFor("the copy") { onMain { page.copyMade.value != null } }
                    assertTrue("a page carrying a share probed for less than the gate's time, took $took ms", took >= AppLoadGate.reachTimeout.inWholeMilliseconds)
                }
                else -> {
                    waitFor("the copy") { onMain { page.copyMade.value != null } }
                    assertEquals("a computer listed offline didn't get exactly one probe", 1, probes.get())
                }
            }
            held.countDown()
            onMain {
                clients.answering = null
                pool.discard(app.id)
            }
        }
    }

    /**
     * An untouched live page back on screen whose computer is gone gives way to its labelled copy
     * with no Can't reach at any moment before it, whether its computer is silent or refuses at
     * once, known away (one probe) or not (5 seconds of probes): one event, one message.
     */
    @Test
    fun testAnUntouchedPageGoesToItsCopyWithNoLabelFirst() {
        for ((silent, known) in listOf(true to false, true to true, false to false, false to true)) {
            val named = "${if (silent) "silent" else "refused"}, ${if (known) "known away" else "nothing known"}"
            // A miss from the round before is long past.
            clockAhead.addAndGet(MembershipNode.MISSED_LATELY_MILLIS + 1_000)
            val app = recipes()
            val reachable = AtomicBoolean(true)
            val page = open(app, reachable = reachable::get) { if (copyMade.value != null) null else live() }
            waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
            reachable.set(false)
            if (known) assertEquals(named, Reach.Unreachable, runBlocking(Dispatchers.Main) { nodes.owner.canReach(app) })
            assertEquals(named, known, onMain { nodes.owner.missedLately(app.host) })
            if (silent) silentWhileAway(reachable)
            // When the label first shows with the live page under it, at each change of what the calls found.
            val said = AtomicLong(-1)
            val back = SystemClock.elapsedRealtime()
            val saying = onMain {
                scope.launch { page.calls.collect { if (it.failing && page.copyMade.value == null) said.compareAndSet(-1, SystemClock.elapsedRealtime() - back) } }
            }
            onMain { page.appeared() }
            waitFor("$named: the copy", 20_000) { onMain { page.copyMade.value != null } }
            waitFor("$named: the label gone under the copy", 2_000) { onMain { !page.calls.value.failing } }
            onMain { saying.cancel() }
            assertEquals("$named: the label showed before the copy, at ${said.get()} ms", -1L, said.get())
            onMain {
                clients.answering = null
                pool.discard(app.id)
            }
        }
    }

    /**
     * A live page with no copy, as a guest's whose owner keeps none for guests, says it can't
     * reach its computer on its return all the same, and keeps its page.
     */
    @Test
    fun testAPageWithNoCopySaysItCantReachOnReturn() {
        val (page, _) = cantReachWithNoCopy()
        assertNull("a page with no copy changed", onMain { page.copyMade.value })
        assertEquals("the label changed the page", "Live", evaluate(page.view, "document.body.innerText"))
    }

    /** The label goes as the computer first answers, a look of its own on screen finding it, with Live again. */
    @Test
    fun testCantReachClearsWithLiveAgainAtTheFirstReach() {
        val (page, reachable) = cantReachWithNoCopy()
        val back = onMain { page.backLive.value }
        reachable.set(true)
        // Its looks come every few seconds.
        waitFor("the label gone", 10_000) { onMain { !page.calls.value.failing } }
        assertEquals("no Live again as the label went", back + 1, onMain { page.backLive.value })
    }

    /**
     * A lock or the app switcher while the return's probe is out: the page has left the screen,
     * so its miss says nothing, there or over the cover, and isn't kept for later.
     */
    @Test
    fun testALockOrTheAppSwitcherDuringTheProbeSaysNothing() {
        for (locked in listOf(true, false)) {
            val named = if (locked) "under the lock" else "in the app switcher"
            val app = recipes()
            val reachable = AtomicBoolean(true)
            val page = open(app, reachable = reachable::get) { if (copyMade.value != null) null else live() }
            waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
            reachable.set(false)
            silentWhileAway(reachable)
            onMain { pool.onScreen = app.id }
            assertTrue("no check on its return", onMain { page.checksStillLive })
            // The probe goes a second in, and is out for 4 seconds.
            Thread.sleep(2_000)
            onMain {
                // The lock takes the app's screen away (LockGate), and the app switcher takes Ovenlight away (AppLifecycle).
                if (locked) pool.onScreen = null else pool.timersPaused = true
            }
            Thread.sleep(SILENT_MILLIS)
            onMain {
                assertFalse("the check went on $named", page.checksStillLive)
                assertFalse("the label came $named", page.calls.value.failing)
                assertNull("the miss $named was kept for later", page.calls.value.missedSince)
                assertNull("the copy came $named", page.copyMade.value)
                pool.timersPaused = false
                pool.onScreen = null
                clients.answering = null
                pool.discard(app.id)
            }
        }
    }

    /**
     * Ovenlight's node started again, as on a return after it closed while away, with its computer
     * listed online but silent, as one whose connector is paused: up, it retries with no computer
     * answering it, each of its looks out for up to its session's 8 seconds, until [paused] is
     * cleared. So it's still retrying as a return's [AppLoadGate.nodeTimeout] ends.
     */
    private fun restartRetrying(paused: AtomicBoolean) {
        paused.set(true)
        onMain {
            val answer = clients.respond!!
            clients.answering = { request ->
                if (paused.get()) {
                    delay(NODE_LOOK_MILLIS)
                    null
                } else {
                    answer(request)
                }
            }
        }
        runBlocking { nodes.owner.restart() }
    }

    /**
     * [app]'s live page back on screen, [touched] or not, with [restartRetrying]'s node, and the
     * elapsed realtime it came back at.
     */
    private fun backWithItsNodeRetrying(app: WebApp, paused: AtomicBoolean, touched: Boolean = false): Pair<AppPage, Long> {
        val page = open(app) { if (copyMade.value != null) null else live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        restartRetrying(paused)
        val back = SystemClock.elapsedRealtime()
        onMain { pool.onScreen = app.id }
        assertTrue("no check on its return", onMain { page.checksStillLive })
        if (touched) touch(page)
        return page to back
    }

    /**
     * A touched page back on screen whose node's second look fails while the check watches says it
     * can't reach its computer then, well before the node's [AppLoadGate.nodeTimeout], as two probes
     * that missed would, and keeps its page. Its first look said nothing. Once the computer answers
     * the node, the label goes with Live again.
     */
    @Test
    fun testATouchedReturnSaysItCantReachAsTheNodesSecondLookFails() {
        val paused = AtomicBoolean()
        val (page, back) = backWithItsNodeRetrying(recipes(), paused, touched = true)
        waitFor("the label", 35_000) { onMain { page.calls.value.failing } }
        val said = SystemClock.elapsedRealtime() - back
        val state = onMain { nodes.owner.state.value }
        waitFor("the check's end", 2_000) { onMain { !page.checksStillLive } }
        assertEquals("the label didn't come with the node's second failed look", NodeState.Retrying(2), state)
        assertNull("gave way to the copy under the person's touch", onMain { page.copyMade.value })
        assertTrue("the label waited for the node's 30 seconds, $said ms", said < AppLoadGate.nodeTimeout.inWholeMilliseconds)
        assertEquals("the label changed the page", "Live", evaluate(page.view, "document.body.innerText"))
        val live = onMain { page.backLive.value }
        paused.set(false)
        waitFor("the label gone", 30_000) { onMain { !page.calls.value.failing } }
        assertEquals("no Live again as the label went", live + 1, onMain { page.backLive.value })
    }

    /**
     * The same with no copy, as a guest's whose owner keeps none for guests: the page says it can't
     * reach its computer as the node's second look fails, and keeps its page. A node that then waits for
     * approval takes the label away without Live again: approval has its own screen.
     */
    @Test
    fun testAReturnWithNoCopyWhoseNodeIsStillRetryingSaysItCantReach() {
        val (page, back) = backWithItsNodeRetrying(recipesWithNoCopy(), AtomicBoolean())
        waitFor("the check's wait", 35_000) { onMain { !page.checksStillLive } }
        val ended = SystemClock.elapsedRealtime() - back
        assertTrue("the node wasn't retrying still", onMain { nodes.owner.state.value is NodeState.Retrying })
        assertTrue("the check waited for the node's 30 seconds, $ended ms", ended < AppLoadGate.nodeTimeout.inWholeMilliseconds)
        assertTrue("a page with no copy didn't say it can't reach its computer", onMain { page.calls.value.failing })
        assertNull("a page with no copy changed", onMain { page.copyMade.value })
        assertEquals("the label changed the page", "Live", evaluate(page.view, "document.body.innerText"))
        val live = onMain { page.backLive.value }
        clients.status[Membership.ownerID] = status("NeedsMachineAuth")
        runBlocking { nodes.owner.restart() }
        waitFor("approval called the computer's fault", 10_000) { onMain { page.calls.value == CallWatch() } }
        assertEquals("approval said Live again", live, onMain { page.backLive.value })
    }

    /**
     * Untouched, with a copy, the page gives way to it as the node's second look fails, with no
     * label at any point: none shows or is announced as the copy takes over.
     */
    @Test
    fun testAnUntouchedReturnWhoseNodeIsStillRetryingGivesWayToItsCopy() {
        val (page, back) = backWithItsNodeRetrying(recipes(), AtomicBoolean())
        var labeled = false
        val end = SystemClock.elapsedRealtime() + 45_000
        while (SystemClock.elapsedRealtime() < end) {
            val (made, failing) = onMain { (page.copyMade.value != null) to page.calls.value.failing }
            labeled = labeled || failing
            if (made) break
            Thread.sleep(10)
        }
        val took = SystemClock.elapsedRealtime() - back
        val state = onMain { nodes.owner.state.value }
        assertFalse("the label showed as the copy took over", labeled)
        assertNotNull("the untouched page didn't give way", onMain { page.copyMade.value })
        assertTrue("the page waited for the node's 30 seconds, $took ms", took < AppLoadGate.nodeTimeout.inWholeMilliseconds)
        assertEquals("the copy didn't come with the node's second failed look", NodeState.Retrying(2), state)
        assertFalse("the label came under the copy", onMain { page.calls.value.failing })
    }

    /**
     * A return whose node is still at its first look as its wait ends blames nothing: the node came
     * up late, and the first handshake it lost is what the retries are for. It starts 18 seconds
     * into the wait, so its first look, out for 8 seconds, misses just before the wait ends, and its
     * second is still out as it does.
     */
    @Test
    fun testAReturnWhoseNodeIsAtItsFirstLookBlamesNothing() {
        val app = recipesWithNoCopy()
        val page = open(app) { live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        runBlocking { nodes.owner.stop() }
        onMain { pool.onScreen = app.id }
        val back = SystemClock.elapsedRealtime()
        assertTrue("no check on its return", onMain { page.checksStillLive })
        Thread.sleep(18_000 - (SystemClock.elapsedRealtime() - back))
        val paused = AtomicBoolean()
        restartRetrying(paused)
        waitFor("the check's wait", 25_000) { onMain { !page.checksStillLive } }
        assertEquals("the node wasn't at its first look still", NodeState.Retrying(1), onMain { nodes.owner.state.value })
        onMain {
            assertFalse("a first look blamed the computer", page.calls.value.failing)
            assertNull("a first look counted a miss", page.calls.value.missedSince)
            pool.onScreen = null
            clients.answering = null
            pool.discard(app.id)
        }
        paused.set(false)
        waitFor("the node up again", 30_000) { onMain { nodes.owner.state.value == NodeState.Ready } }
    }

    /**
     * A return whose node can't tell whether the computer answers blames nothing as its wait ends:
     * not with the phone offline, which is the phone's to say, nor with a node waiting for
     * approval, which has its own screen, nor with a node that's failed (not stuck) or off, which
     * isn't up to ask.
     */
    @Test
    fun testAReturnWhoseNodeCantSayBlamesNothing() {
        val online = TailnetCore.online.value
        try {
            for (named in listOf("offline", "approval", "failed", "off")) {
                val app = recipesWithNoCopy()
                val page = open(app) { live() }
                waitFor("$named: the live page") { onMain { page.hasLoadedOnce.value } }
                when (named) {
                    "offline" -> {
                        restartRetrying(AtomicBoolean())
                        onMain { TailnetCore.pretend(online = false) }
                    }
                    "approval" -> {
                        clients.status[Membership.ownerID] = status("NeedsMachineAuth")
                        runBlocking { nodes.owner.restart() }
                    }
                    "failed" -> {
                        clients.status[Membership.ownerID] = status("Stopped")
                        runBlocking { nodes.owner.restart() }
                    }
                    else -> runBlocking { nodes.owner.stop() }
                }
                onMain { pool.onScreen = app.id }
                assertTrue("$named: no check on its return", onMain { page.checksStillLive })
                waitFor("$named: the check's wait", 35_000) { onMain { !page.checksStillLive } }
                onMain {
                    assertFalse("$named: the node is stuck, which ends the check", nodes.owner.state.value.isStuck)
                    assertFalse("$named: blamed the computer", page.calls.value.failing)
                    assertNull("$named: counted a miss", page.calls.value.missedSince)
                    pool.onScreen = null
                    clients.answering = null
                    pool.discard(app.id)
                    TailnetCore.pretend(online = online)
                }
                if (named != "off") {
                    // Up again for the next case.
                    connect(app)
                    runBlocking { nodes.owner.restart() }
                    waitFor("$named: the node up again", 20_000) { onMain { nodes.owner.state.value == NodeState.Ready } }
                }
            }
        } finally {
            onMain { TailnetCore.pretend(online = online) }
        }
    }

    /**
     * A call that reaches the computer during the node's wait means it isn't gone: the node's
     * second failed look blames nothing, and with a copy the page stays live.
     */
    @Test
    fun testACallThatReachesTheComputerDuringTheNodesWaitBlamesNothing() {
        for (copy in listOf(false, true)) {
            val app = if (copy) recipes() else recipesWithNoCopy()
            val paused = AtomicBoolean()
            val (page, _) = backWithItsNodeRetrying(app, paused)
            Thread.sleep(2_000)
            onMain { page.called(reached = true) }
            waitFor("the check's wait", 35_000) { onMain { !page.checksStillLive } }
            onMain {
                assertFalse("the page said it can't reach a computer that answered", page.calls.value.failing)
                assertNull("a computer that answered counted a miss", page.calls.value.missedSince)
                if (copy) assertNull("a computer that answered gave way to its copy", page.copyMade.value)
                pool.onScreen = null
                clients.answering = null
                pool.discard(app.id)
            }
            paused.set(false)
            waitFor("the node up again", 30_000) { onMain { nodes.owner.state.value == NodeState.Ready } }
        }
    }

    /**
     * A lock or the app switcher during the node's wait ends the check with nothing said: the page
     * has left the screen, and the wait would count the time away against the computer.
     */
    @Test
    fun testALockOrTheAppSwitcherDuringTheNodesWaitSaysNothing() {
        for (locked in listOf(true, false)) {
            val named = if (locked) "under the lock" else "in the app switcher"
            val app = recipesWithNoCopy()
            val paused = AtomicBoolean()
            val (page, _) = backWithItsNodeRetrying(app, paused)
            Thread.sleep(2_000)
            onMain {
                // The lock takes the app's screen away (LockGate), and the app switcher takes Ovenlight away (AppLifecycle).
                if (locked) pool.onScreen = null else pool.timersPaused = true
            }
            Thread.sleep(1_500)
            onMain {
                assertFalse("the check went on $named", page.checksStillLive)
                assertFalse("the label came $named", page.calls.value.failing)
                assertNull("a miss came $named", page.calls.value.missedSince)
                assertNull("the copy came $named", page.copyMade.value)
                pool.timersPaused = false
                pool.onScreen = null
                clients.answering = null
                pool.discard(app.id)
            }
            paused.set(false)
            waitFor("$named: the node up again", 30_000) { onMain { nodes.owner.state.value == NodeState.Ready } }
        }
    }

    /**
     * A node whose second look failed before the page showed, as under the lock after a slow
     * unlock, decides nothing on looks the check didn't watch: the page says it can't reach the
     * computer once a look fails while it watches.
     */
    @Test
    fun testAReturnWhoseNodeFailedItsLooksBeforeThePageShowedWaitsForTheNext() {
        val app = recipesWithNoCopy()
        val page = open(app) { live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        val paused = AtomicBoolean()
        restartRetrying(paused)
        waitFor("the node's second failed look", 30_000) { onMain { nodes.owner.state.value == NodeState.Retrying(2) } }
        onMain { pool.onScreen = app.id }
        assertTrue("no check on its return", onMain { page.checksStillLive })
        // Look 3 fails no sooner than 5 seconds after Retrying(2): a pause of a second, then the look.
        Thread.sleep(3_000)
        assertFalse("looks before the page showed said it can't reach", onMain { page.calls.value.failing })
        waitFor("the label", 20_000) { onMain { page.calls.value.failing } }
        assertEquals("the label didn't wait for a look the check watched", NodeState.Retrying(3), onMain { nodes.owner.state.value })
        onMain {
            pool.onScreen = null
            clients.answering = null
            pool.discard(app.id)
        }
        paused.set(false)
        waitFor("the node up again", 40_000) { onMain { nodes.owner.state.value == NodeState.Ready } }
    }

    /**
     * A phone offline at any step since the page came back decides nothing early, since its node's
     * looks may have failed on the phone's own network: the node's 30 seconds decide, as before.
     */
    @Test
    fun testAReturnOfflineAtAStepWaitsForTheNodesThirtySeconds() {
        val online = TailnetCore.online.value
        try {
            val app = recipesWithNoCopy()
            val paused = AtomicBoolean()
            val (page, back) = backWithItsNodeRetrying(app, paused)
            onMain { TailnetCore.pretend(online = false) }
            Thread.sleep(1_500)
            onMain { TailnetCore.pretend(online = true) }
            waitFor("the node's second failed look", 30_000) { onMain { nodes.owner.state.value.let { it is NodeState.Retrying && it.attempt >= 2 } } }
            Thread.sleep(3_000)
            assertFalse("a phone offline at a step decided early", onMain { page.calls.value.failing })
            waitFor("the check's wait", 35_000) { onMain { !page.checksStillLive } }
            val ended = SystemClock.elapsedRealtime() - back
            assertTrue("the node's 30 seconds said nothing", onMain { page.calls.value.failing })
            assertTrue("the label came before the node's wait was up, $ended ms", ended >= AppLoadGate.nodeTimeout.inWholeMilliseconds)
            onMain {
                pool.onScreen = null
                clients.answering = null
                pool.discard(app.id)
            }
            paused.set(false)
            waitFor("the node up again", 40_000) { onMain { nodes.owner.state.value == NodeState.Ready } }
        } finally {
            onMain { TailnetCore.pretend(online = online) }
        }
    }

    /**
     * Try again after the label a node's second look brought takes the node's next failed look as
     * its answer, rather than the node's 30 seconds. The look that brought the label doesn't answer it.
     */
    @Test
    fun testTryAgainAfterTheNodesSecondLookTakesItsNextLook() {
        val app = recipesWithNoCopy()
        val paused = AtomicBoolean()
        val (page, _) = backWithItsNodeRetrying(app, paused)
        waitFor("the label", 35_000) { onMain { page.calls.value.failing } }
        assertEquals("the label didn't come with the node's second failed look", NodeState.Retrying(2), onMain { nodes.owner.state.value })
        onMain { page.tryCallsAgain() }
        assertTrue("Try again isn't looking", onMain { page.calls.value.looking })
        Thread.sleep(AppLoadGate.quietRetryInterval.inWholeMilliseconds + 1_000)
        assertTrue("a look that failed before the tap answered Try again", onMain { page.calls.value.looking || nodes.owner.state.value != NodeState.Retrying(2) })
        waitFor("the node's next failed look", 20_000) { onMain { nodes.owner.state.value == NodeState.Retrying(3) } }
        val failed = SystemClock.elapsedRealtime()
        waitFor("Try again's answer", 10_000) { onMain { !page.calls.value.looking } }
        val took = SystemClock.elapsedRealtime() - failed
        assertTrue("Try again waited past its next step, $took ms", took < AppLoadGate.quietRetryInterval.inWholeMilliseconds + 1_000)
        assertTrue("Can't reach went while the computer stayed silent", onMain { page.calls.value.failing })
        onMain {
            pool.onScreen = null
            clients.answering = null
            pool.discard(app.id)
        }
        paused.set(false)
        waitFor("the node up again", 40_000) { onMain { nodes.owner.state.value == NodeState.Ready } }
    }

    /**
     * Try again over a copy restarts a ready node that no computer has answered since it started,
     * as one that came up while its computer slept, once for two quick taps. The copy stays on
     * screen, looking, while the node starts again.
     */
    @Test
    fun testTryAgainOverACopyRestartsANodeNoComputerHasAnswered() {
        val app = recipes()
        connect(app, reachable = { false })
        waitFor("the node ready after its looks", 40_000) { onMain { nodes.owner.state.value == NodeState.Ready } }
        val page = onMain { pool.page(app).apply { testAnswers = { if (copyMade.value == null) live() else null } }.also { pool.onScreen = app.id } }
        waitFor("the copy", 10_000) { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        assertEquals("two quick taps didn't restart the node once", 1, restartsOfTheOwnersNode { page.reload() })
        assertNotNull("the copy went as the node started again", onMain { page.copyMade.value })
        assertEquals(AppLoadGate.Copy, onMain { page.gate.value })
        assertTrue("the copy doesn't say it's looking", onMain { page.lookingForLive.value })
    }

    /**
     * Try again on Can't Reach, for an app with no copy whose page never loaded, restarts a ready
     * node that no computer has answered since it started once its look through the node misses,
     * once for two quick taps.
     */
    @Test
    fun testTryAgainOnCantReachRestartsANodeNoComputerHasAnswered() {
        val page = cantReachBeforeItsFirstPage()
        assertEquals("two quick taps didn't restart the node once", 1, restartsOfTheOwnersNode { page.reload() })
        assertFalse(onMain { page.hasLoadedOnce.value })
    }

    /**
     * Try again on Can't Reach looks through the node first: a computer that answers it, awake
     * again with its path working, loads the app with no restart.
     */
    @Test
    fun testTryAgainOnCantReachLoadsWithNoRestartWhenTheComputerAnswers() {
        val reachable = AtomicBoolean(false)
        val page = cantReachBeforeItsFirstPage(reachable)
        val restarted = restartsOfTheOwnersNode {
            reachable.set(true)
            page.reload()
        }
        assertEquals("Try again restarted a node its computer answered", 0, restarted)
        waitFor("the app loaded") { onMain { page.hasLoadedOnce.value } }
    }

    /**
     * A second Try again on Can't Reach while the first one's look is still out cuts that look
     * short, which restarts nothing: with the computer answering by then, the app loads with no
     * restart.
     */
    @Test
    fun testASecondTryAgainOverALookStillOutRestartsNothingForIt() {
        val reachable = AtomicBoolean(false)
        val page = cantReachBeforeItsFirstPage(reachable)
        silentWhileAway(reachable)
        val before = onMain { clients.nodes.size }
        onMain { page.reload() }
        Thread.sleep(1_000)
        reachable.set(true)
        onMain { page.reload() }
        waitFor("the app loaded") { onMain { page.hasLoadedOnce.value } }
        Thread.sleep(1_000)
        assertEquals("the look the second tap cut short restarted the node", 0, onMain { clients.nodes.size } - before)
    }

    /** A page dropped while Try again's look on Can't Reach is out, as the pool drops one, restarts no node. */
    @Test
    fun testAPageDroppedDuringTryAgainsLookRestartsNoNode() {
        val reachable = AtomicBoolean(false)
        val page = cantReachBeforeItsFirstPage(reachable)
        silentWhileAway(reachable)
        val before = onMain { clients.nodes.size }
        onMain { page.reload() }
        Thread.sleep(1_000)
        onMain { pool.discard(page.app.id) }
        Thread.sleep(SILENT_MILLIS)
        assertEquals("the dropped page's look restarted the node", 0, onMain { clients.nodes.size } - before)
    }

    /**
     * Reopening an app that shows Can't Reach tries again with its node as it is: a restart at
     * every open would never let the node settle while its computer sleeps.
     */
    @Test
    fun testReopeningCantReachRestartsNoNode() {
        val page = cantReachBeforeItsFirstPage()
        assertEquals("a reopen restarted the node", 0, restartsOfTheOwnersNode { page.reopened(fromLauncher = true) })
        assertEquals(NodeState.Ready, onMain { nodes.owner.state.value })
    }

    /** Can't Reach for an app with no copy whose page never loaded, through a ready node that no computer has answered since it started. */
    private fun cantReachBeforeItsFirstPage(reachable: AtomicBoolean = AtomicBoolean(false)): AppPage {
        val app = recipesWithNoCopy()
        connect(app, reachable = reachable::get)
        waitFor("the node ready after its looks", 40_000) { onMain { nodes.owner.state.value == NodeState.Ready } }
        val page = onMain { pool.page(app).apply { testAnswers = { live() } }.also { pool.onScreen = app.id } }
        waitFor("Can't Reach at the limit", 30_000) { onMain { page.gate.value == AppLoadGate.Unreachable } }
        return page
    }

    /**
     * Try again under a live page's Can't reach restarts a ready node that no computer has answered
     * since it started, once for two quick taps. The page stays as it is, looking.
     */
    @Test
    fun testTryAgainUnderCantReachRestartsANodeNoComputerHasAnswered() {
        val page = cantReachThroughARestartedNode()
        var looking = false
        val restarted = restartsOfTheOwnersNode {
            page.tryCallsAgain()
            looking = page.calls.value.looking
        }
        assertEquals("two quick taps didn't restart the node once", 1, restarted)
        assertTrue("the label didn't say it's looking", looking)
        assertTrue(onMain { page.hasLoadedOnce.value })
        assertNull(onMain { page.copyMade.value })
    }

    /**
     * Try again keeps a ready node that the app's computer has answered since it started, here by a
     * page's call before the calls missed again: its path works, and a restart would only cut the
     * page's connections.
     */
    @Test
    fun testTryAgainKeepsANodeAComputerHasAnswered() {
        val page = cantReachThroughARestartedNode()
        val host = Discovery.normalizedHost(page.app.host)
        onMain { pool.called(page.routeKey, host, reached = true) }
        waitFor("Can't reach gone with the call that reached") { onMain { !page.calls.value.failing } }
        // A miss within [CallWatch.confirm] of a reach doesn't count.
        Thread.sleep(CallWatch.confirm.inWholeMilliseconds + 200)
        onMain { pool.called(page.routeKey, host, reached = false) }
        waitFor("Can't reach again", 20_000) { onMain { page.calls.value.failing } }
        assertEquals("Try again restarted a node its app's computer had answered", 0, restartsOfTheOwnersNode { page.tryCallsAgain() })
        assertEquals(NodeState.Ready, onMain { nodes.owner.state.value })
    }

    /**
     * A call from a page that reached a host on the public internet, a web font say, isn't the
     * app's computer answering: Try again still restarts the node.
     */
    @Test
    fun testTryAgainRestartsANodeOnlyThePublicInternetAnswered() {
        val page = cantReachThroughARestartedNode()
        onMain { pool.called(page.routeKey, "fonts.example.com", reached = true) }
        assertTrue(onMain { page.calls.value.failing })
        assertEquals("a public host's answer kept the node", 1, restartsOfTheOwnersNode { page.tryCallsAgain() })
    }

    /** Offline, Try again restarts nothing: no computer could have answered the node. */
    @Test
    fun testTryAgainOfflineRestartsNoNode() {
        val page = cantReachThroughARestartedNode()
        try {
            onMain { TailnetCore.pretend(online = false) }
            assertEquals("Try again restarted the node with the phone offline", 0, restartsOfTheOwnersNode { page.tryCallsAgain() })
        } finally {
            onMain { TailnetCore.pretend(online = true) }
        }
    }

    /**
     * A live page with no copy, on screen saying it can't reach its computer, whose node restarted
     * while the computer was gone, as a long trip restarts it: no computer has answered the new node.
     */
    private fun cantReachThroughARestartedNode(): AppPage {
        val app = recipesWithNoCopy()
        val reachable = AtomicBoolean(true)
        val page = open(app, reachable = reachable::get) { live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        reachable.set(false)
        runBlocking(Dispatchers.Main) { nodes.owner.restart() }
        waitFor("the restarted node ready after its looks", 40_000) { onMain { nodes.owner.state.value == NodeState.Ready } }
        onMain { pool.onScreen = app.id }
        // The return's check probes once, since the node's looks already missed, and the calls' look says it.
        waitFor("the page saying it can't reach its computer", 20_000) { onMain { page.calls.value.failing } }
        return page
    }

    /** Taps [tap] twice in quick succession, and returns how many times the owner's node restarted in the next few seconds, by the nodes made. */
    private fun restartsOfTheOwnersNode(tap: () -> Unit): Int {
        val before = onMain { clients.nodes.size }
        onMain {
            tap()
            tap()
        }
        val end = SystemClock.elapsedRealtime() + 2_000
        while (onMain { clients.nodes.size } == before && SystemClock.elapsedRealtime() < end) Thread.sleep(50)
        Thread.sleep(2_000)
        return onMain { clients.nodes.size } - before
    }

    /**
     * A page touched between two probes that missed, while its copy could still take its place,
     * says it can't reach the computer at the next miss, and keeps its page.
     */
    @Test
    fun testAPageTouchedBetweenMissesSaysItAtTheNext() {
        // A miss from the round before is long past.
        clockAhead.addAndGet(MembershipNode.MISSED_LATELY_MILLIS + 1_000)
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val page = open(app, reachable = reachable::get) { if (copyMade.value != null) null else live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        reachable.set(false)
        silentWhileAway(reachable)
        val back = SystemClock.elapsedRealtime()
        onMain { pool.onScreen = app.id }
        assertTrue("no check on its return", onMain { page.checksStillLive })
        // The first probe goes a second in and misses 4 seconds later, and the second goes out.
        Thread.sleep(1_000 + SILENT_MILLIS + 1_500 - (SystemClock.elapsedRealtime() - back))
        assertFalse("the first miss said it before a copy that could still come", onMain { page.calls.value.failing })
        val touched = SystemClock.elapsedRealtime()
        touch(page)
        waitFor("the label", SILENT_MILLIS + 3_000) { onMain { page.calls.value.failing } }
        val took = SystemClock.elapsedRealtime() - touched
        assertTrue("the label waited past the next miss, $took ms", took < SILENT_MILLIS + 1_500)
        waitFor("the check's end", 10_000) { onMain { !page.checksStillLive } }
        onMain {
            assertNull("the touched page gave way to its copy", page.copyMade.value)
            pool.onScreen = null
            clients.answering = null
            pool.discard(app.id)
        }
    }

    /**
     * A page that says it can't reach its computer, back on screen untouched with its copy, gives
     * way to the copy with no label first: the return's check holds the miss, and nothing else
     * looks meanwhile.
     */
    @Test
    fun testALabelledPageBackUntouchedGoesToItsCopyWithNoLabelFirst() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val page = open(app, reachable = reachable::get) { if (copyMade.value != null) null else live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        reachable.set(false)
        // Touched as it came back, it says it can't reach the computer, and stays.
        onMain { pool.onScreen = app.id }
        assertTrue("no check on its return", onMain { page.checksStillLive })
        touch(page)
        waitFor("the check's end", 15_000) { onMain { !page.checksStillLive } }
        assertTrue("the touched page didn't say it can't reach its computer", onMain { page.calls.value.failing })
        assertNull("the touched page gave way to its copy", onMain { page.copyMade.value })
        onMain { pool.onScreen = null }
        waitFor("the label gone off screen", 2_000) { onMain { !page.calls.value.failing } }
        assertNotNull("off screen, it forgot the computer didn't answer", onMain { page.calls.value.missedSince })
        // Back, untouched.
        val said = AtomicBoolean()
        val saying = onMain {
            scope.launch { page.calls.collect { if (it.failing && page.copyMade.value == null) said.set(true) } }
        }
        onMain { pool.onScreen = app.id }
        assertTrue("no check on its second return", onMain { page.checksStillLive })
        waitFor("the copy", 20_000) { onMain { page.copyMade.value != null } }
        onMain { saying.cancel() }
        assertFalse("the label showed before the copy", said.get())
        onMain {
            pool.onScreen = null
            clients.answering = null
            pool.discard(app.id)
        }
    }

    /**
     * A page that says it can't reach its computer leaves the looking to its return's check, and
     * still has a look for the computer however that check ends early: back from the lock (which on
     * Android is the page leaving the screen) or the app switcher, under a newer return's check, and
     * after a call that reached the computer as a probe was out, then one that missed. Each time it
     * says Can't reach again, and the label goes once the computer answers.
     */
    @Test
    fun testALabelledPageBackStillLooksHoweverItsCheckEnds() {
        for (way in listOf("the lock", "the app switcher", "a newer check", "a reach")) {
            val app = recipesWithNoCopy()
            val reachable = AtomicBoolean(true)
            val page = open(app, reachable = reachable::get) { live() }
            waitFor("$way: the live page") { onMain { page.hasLoadedOnce.value } }
            reachable.set(false)
            onMain { pool.onScreen = app.id }
            waitFor("$way: the label", 20_000) { onMain { !page.checksStillLive && page.calls.value.failing } }
            silentWhileAway(reachable)
            onMain { pool.onScreen = null }
            waitFor("$way: the label gone off screen", 2_000) { onMain { !page.calls.value.failing } }
            onMain { pool.onScreen = app.id }
            assertTrue("$way: no check on its return", onMain { page.checksStillLive })
            when (way) {
                "the lock" -> {
                    onMain { pool.onScreen = null }
                    waitFor("$way: the check's end", 3_000) { onMain { !page.checksStillLive } }
                    onMain { pool.onScreen = app.id }
                }
                "the app switcher" -> {
                    onMain { pool.timersPaused = true }
                    waitFor("$way: the check's end", 3_000) { onMain { !page.checksStillLive } }
                    onMain {
                        pool.timersPaused = false
                        page.appeared(cameToFront = true)
                    }
                }
                "a newer check" -> onMain { page.appeared(cameToFront = true) }
                else -> {
                    // The probe goes a second in, and is out for 4 seconds.
                    Thread.sleep(2_000)
                    onMain { page.called(reached = true) }
                    val reached = SystemClock.elapsedRealtime()
                    waitFor("$way: the check's end", 6_000) { onMain { !page.checksStillLive } }
                    assertNull("$way: a computer that answered kept its miss", onMain { page.calls.value.missedSince })
                    // A miss within [CallWatch.confirm] of a reach doesn't count.
                    Thread.sleep(maxOf(0, reached + CallWatch.confirm.inWholeMilliseconds + 200 - SystemClock.elapsedRealtime()))
                    onMain { page.called(reached = false) }
                }
            }
            waitFor("$way: Can't reach again", 12_000) { onMain { page.calls.value.failing } }
            reachable.set(true)
            waitFor("$way: the label gone once the computer answered", 12_000) { onMain { !page.calls.value.failing } }
            onMain {
                pool.onScreen = null
                clients.answering = null
                pool.discard(app.id)
            }
        }
    }

    /**
     * A live page back on screen with text the person typed still in it says it can't reach its
     * computer, and keeps its page and their text.
     */
    @Test
    fun testATypedPageSaysItCantReachAndKeepsItsText() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val page = open(app, reachable = reachable::get) { if (copyMade.value != null) null else live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        assertEquals("true", evaluate(page.view, typeField("milk")))
        evaluate(page.view, "document.activeElement.blur()")
        reachable.set(false)
        onMain { page.appeared() }
        waitFor("the check's probes", 20_000) { onMain { !page.checksStillLive } }
        assertNull("the page typed in gave way to its copy", onMain { page.copyMade.value })
        assertTrue("the page typed in didn't say it can't reach its computer", onMain { page.calls.value.failing })
        assertEquals("the label touched what they typed", "true", evaluate(page.view, "document.querySelector('input').value === 'milk'"))
    }

    /**
     * The phone offline: no probe goes, so nothing blames the computer, and a probe the phone's
     * own network cut short doesn't either.
     */
    @Test
    fun testThePhoneOfflineBlamesNoComputer() {
        val online = TailnetCore.online.value
        try {
            val app = recipes()
            val reachable = AtomicBoolean(true)
            val page = open(app, reachable = reachable::get) { if (copyMade.value != null) null else live() }
            waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
            val probes = AtomicInteger()
            onMain {
                val answer = clients.respond!!
                clients.answering = { request ->
                    if (request.url.toString() == "${app.startURL}.well-known/ovenlight.json") probes.incrementAndGet()
                    answer(request)
                }
                TailnetCore.pretend(online = false)
            }
            reachable.set(false)
            onMain { page.appeared() }
            Thread.sleep(5_000)
            assertEquals("a probe went with the phone offline", 0, probes.get())
            onMain {
                assertFalse("the phone offline blamed the computer", page.calls.value.failing)
                page.endLiveCheck()
                clients.answering = null
                pool.discard(app.id)
                TailnetCore.pretend(online = true)
            }

            // A miss from the round before is long past.
            clockAhead.addAndGet(MembershipNode.MISSED_LATELY_MILLIS + 1_000)
            val other = recipes()
            val otherReachable = AtomicBoolean(true)
            val probing = open(other, reachable = otherReachable::get) { if (copyMade.value != null) null else live() }
            waitFor("the other live page") { onMain { probing.hasLoadedOnce.value } }
            otherReachable.set(false)
            silentWhileAway(otherReachable)
            onMain { probing.appeared() }
            // Offline while the probe is out, which misses 4 seconds after it went, a second in.
            Thread.sleep(2_000)
            onMain { TailnetCore.pretend(online = false) }
            Thread.sleep(SILENT_MILLIS)
            onMain {
                assertFalse("a probe cut short by the phone's own network blamed the computer", probing.calls.value.failing)
                assertNull("a probe cut short by the phone's own network counted as a miss", probing.calls.value.missedSince)
                probing.endLiveCheck()
            }
        } finally {
            onMain { TailnetCore.pretend(online = online) }
        }
    }

    /**
     * One quick miss on a return, then an answer, says nothing at all: no label and no Live again,
     * as [CallWatch.confirm] holds the label for a look that still misses.
     */
    @Test
    fun testAQuickMissThenAnAnswerFlashesNothing() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val page = open(app, reachable = reachable::get) { if (copyMade.value != null) null else live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        // Known away, so the return makes one probe, which is refused at once.
        reachable.set(false)
        assertEquals(Reach.Unreachable, runBlocking(Dispatchers.Main) { nodes.owner.canReach(app) })
        val flashed = AtomicBoolean(false)
        onMain {
            scope.launch { page.calls.collect { if (it.failing) flashed.set(true) } }
            pool.onScreen = app.id
            // Touched, so the page stays live.
            val now = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val touch = MotionEvent.obtain(now, now, action, 10f, 10f, 0)
                page.view.dispatchTouchEvent(touch)
                touch.recycle()
            }
        }
        waitFor("the check's probe", 20_000) { onMain { !page.checksStillLive } }
        val back = onMain {
            assertNull("the touched page gave way to its copy", page.copyMade.value)
            assertNotNull("the miss wasn't counted", page.calls.value.missedSince)
            page.backLive.value
        }
        reachable.set(true)
        waitFor("the answer", 10_000) { onMain { page.calls.value.missedSince == null } }
        assertFalse("a quick miss then an answer flashed the label", flashed.get())
        assertEquals("Live again after a label that never showed", back, onMain { page.backLive.value })
    }

    /** A return whose computer answers says nothing, and a page with no copy probes once. */
    @Test
    fun testAHealthyReturnSaysNothing() {
        val app = recipesWithNoCopy()
        val page = open(app) { live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        val probes = AtomicInteger()
        val back = onMain {
            val answer = clients.respond!!
            clients.answering = { request ->
                if (request.url.toString() == "${app.startURL}.well-known/ovenlight.json") probes.incrementAndGet()
                answer(request)
            }
            page.appeared()
            page.backLive.value
        }
        assertTrue("no check on its return", onMain { page.checksStillLive })
        waitFor("the check", 20_000) { onMain { !page.checksStillLive } }
        onMain {
            assertFalse("a computer that answered was blamed", page.calls.value.failing)
            assertNull(page.calls.value.missedSince)
            assertEquals("Live again with nothing to come back from", back, page.backLive.value)
        }
        assertEquals("a healthy return probed more than once", 1, probes.get())
    }

    /**
     * The calls' look, after a return that kept the page, with its probe out as Ovenlight leaves for
     * the app switcher: the page's look ends there, so its miss says nothing, and one not yet
     * confirmed isn't kept.
     */
    @Test
    fun testTheCallsLookSaysNothingUnderTheAppSwitcher() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val page = open(app, reachable = reachable::get) { if (copyMade.value != null) null else live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        // Known away, so the return makes one probe, refused at once: a miss not yet confirmed.
        reachable.set(false)
        assertEquals(Reach.Unreachable, runBlocking(Dispatchers.Main) { nodes.owner.canReach(app) })
        onMain {
            pool.onScreen = app.id
            // Touched, so the page stays live and its calls' looks go on.
            val now = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val touch = MotionEvent.obtain(now, now, action, 10f, 10f, 0)
                page.view.dispatchTouchEvent(touch)
                touch.recycle()
            }
        }
        waitFor("the check's probe", 20_000) { onMain { !page.checksStillLive } }
        assertNotNull("the miss wasn't counted", onMain { page.calls.value.missedSince })
        // The next look goes to a computer that takes 4 seconds to miss: Ovenlight leaves a second in.
        val taken = AtomicInteger()
        onMain {
            val answer = clients.respond!!
            clients.answering = { request ->
                if (reachable.get()) {
                    answer(request)
                } else {
                    taken.incrementAndGet()
                    delay(SILENT_MILLIS)
                    null
                }
            }
        }
        waitFor("a look", 5_000) { taken.get() > 0 }
        Thread.sleep(1_000)
        onMain { pool.timersPaused = true }
        Thread.sleep(SILENT_MILLIS)
        onMain {
            assertFalse("the label came in the app switcher", page.calls.value.failing)
            assertNull("the miss in the app switcher was kept", page.calls.value.missedSince)
            pool.timersPaused = false
        }
    }

    /**
     * A call that reaches the computer while the return's probe is out: the computer isn't gone,
     * so the untouched page stays live, though the probe itself misses.
     */
    @Test
    fun testAReachDuringTheReturnsProbeKeepsThePageLive() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val page = open(app, reachable = reachable::get) { if (copyMade.value != null) null else live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        reachable.set(false)
        silentWhileAway(reachable)
        onMain { page.appeared() }
        // The probe goes a second in and is out for 4 seconds: one of the page's calls reaches the computer meanwhile.
        Thread.sleep(2_000)
        onMain { page.called(reached = true) }
        waitFor("the check", 20_000) { onMain { !page.checksStillLive } }
        assertNull("the page gave way to its copy though its computer answered", onMain { page.copyMade.value })
        assertFalse("the page said it can't reach a computer that answered", onMain { page.calls.value.failing })
    }

    /**
     * A share that ends while the return's check probes again, after a miss that said Can't reach:
     * the computer answers that this phone isn't invited, and the check ends the calls rather than
     * leaving the label up with no look to clear it.
     */
    @Test
    fun testAShareThatEndsDuringTheReturnsCheckClearsCantReach() {
        // Its own registry: the app's real guests sweep a shared app that their membership store doesn't know.
        val registry = AppRegistry(
            File(temp.root, "guest-apps"), session = { null },
            webData = object : AppRegistry.WebData {
                override fun discard(app: UUID) {}
                override suspend fun clear(store: UUID) {}
                override suspend fun delete(store: UUID) {}
                override suspend fun stores(): List<UUID> = emptyList()
            },
            iconPNG = { null }, scope = scope,
        )
        onMain { pool.guests = GuestManager(nodes, registry, Router(), scope, SystemClock::uptimeMillis, log = {}) }
        val host = "laptop.tailabc123.ts.net"
        // 0: shared, 1: the computer doesn't answer, 2: the owner stopped sharing it.
        val answer = AtomicInteger(0)
        clients.anyStatus = status("Running", peers = """"k1":{"HostName":"laptop","DNSName":"$host.","Online":true,"UserID":1}""")
        clients.answering = { request ->
            when (request.url.encodedPath) {
                "/__ovenlight/claim" -> FetchResponse(200, """{"name":"Sam"}""".toByteArray())
                "/__ovenlight/whoami" -> when (answer.get()) {
                    0 -> FetchResponse(200, """{"role":"guest","user":"Sam","userId":"guest:p-sam"}""".toByteArray())
                    // Silent, until the node's quick session would give up.
                    1 -> {
                        delay(SILENT_MILLIS)
                        null
                    }
                    else -> FetchResponse(403, headers = mapOf(ConnectorError.header to "not_invited"))
                }
                else -> if (request.method == "HEAD") FetchResponse(200) else null
            }
        }
        val invite = InviteLink.parse(
            URI(
                "ovenlight://join?app=recipes&control=https%3A%2F%2Fcontrolplane.tailscale.com&host=$host&invite=9d8c7b6a5f" +
                    "&key=" + "tskey-auth-" + "kGuest1-NotReal" + "&name=Recipe+Box&owner=Riley&to=Sam&v=1",
            ),
            allowLocalHTTP = false,
        )
        runBlocking(Dispatchers.Main) { pool.guests.accept(invite) }
        waitFor("joined") { onMain { pool.guests.phase(invite) is JoinPhase.Joined } }
        val app = onMain { registry.apps.single() }
        val page = onMain { pool.page(app).apply { testAnswers = { live() } } }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        // Silent, so the first probe's miss says Can't reach and the check probes again a second on.
        answer.set(1)
        onMain { pool.onScreen = app.id }
        waitFor("the first miss", 10_000) { onMain { page.calls.value.failing } }
        // The owner stops sharing it before the next probe.
        answer.set(2)
        waitFor("the check", 10_000) { onMain { !page.checksStillLive } }
        onMain {
            assertFalse("Can't reach stayed up after the share ended", page.calls.value.failing)
            assertNull("the check kept a miss after the share ended", page.calls.value.missedSince)
        }
    }

    /**
     * Try again while the return's check has a probe out: that probe's miss leaves the answer to
     * Try again's own look, so Can't reach isn't said again before it.
     */
    @Test
    fun testTryAgainDuringTheReturnsCheckWaitsForItsOwnLook() {
        val app = recipesWithNoCopy()
        val reachable = AtomicBoolean(true)
        val page = open(app, reachable = reachable::get) { live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        reachable.set(false)
        val taken = AtomicInteger()
        onMain {
            val answer = clients.respond!!
            clients.answering = { request ->
                if (reachable.get()) {
                    answer(request)
                } else {
                    taken.incrementAndGet()
                    delay(SILENT_MILLIS)
                    null
                }
            }
            pool.onScreen = app.id
        }
        waitFor("the first miss", 10_000) { onMain { page.calls.value.failing } }
        // The check's second probe goes out a second later: Try again comes while it's out, late
        // enough that its own look misses after the check has ended.
        waitFor("the check's second probe", 3_000) { taken.get() >= 2 }
        Thread.sleep(1_500)
        onMain {
            page.tryCallsAgain()
            assertTrue("Try again isn't looking", page.calls.value.looking)
        }
        waitFor("the check", 10_000) { onMain { !page.checksStillLive } }
        onMain {
            assertTrue("the check's miss answered for Try again before its own look did", page.calls.value.looking)
            assertTrue("Can't reach went while the computer stayed silent", page.calls.value.failing)
        }
    }

    /**
     * A touch that comes as the copy gets ready, after the check found the page untouched, keeps
     * the live page all the same, even one that comes while the page is still answering whether
     * the person is acting in it.
     */
    @Test
    fun testATouchWhileTheCopyOpensKeepsTheLivePage() {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val page = open(app, reachable = reachable::get) { if (copyMade.value != null) null else live() }
        waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
        evaluate(page.view, "window.kept = 'yes'")
        // The store's lock, held so the copy's opening waits as it counts its fetch.
        @Suppress("UNCHECKED_CAST")
        val locks = CopyStore::class.java.getDeclaredField("locks").apply { isAccessible = true }.get(CopyStore.shared) as ConcurrentHashMap<UUID, Any>
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        thread {
            synchronized(locks.computeIfAbsent(app.dataStoreID) { Any() }) {
                held.countDown()
                release.await(60, TimeUnit.SECONDS)
            }
        }
        held.await()
        try {
            reachable.set(false)
            onMain { page.appeared() }
            waitFor("the copy's opening, held", 20_000) {
                Thread.getAllStackTraces().any { (blocked, stack) ->
                    blocked.state == Thread.State.BLOCKED && stack.any { it.className == CopyStore::class.java.name && it.methodName == "fetching" }
                }
            }
            // Busy past the last check's question to the page (two seconds at most), so that's still waiting as the touch comes.
            onMain { page.view.evaluateJavascript("{ const end = Date.now() + 2500; while (Date.now() < end); }", null) }
        } finally {
            release.countDown()
        }
        Thread.sleep(1_000)
        onMain {
            val now = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val touch = MotionEvent.obtain(now, now, action, 10f, 10f, 0)
                page.view.dispatchTouchEvent(touch)
                touch.recycle()
            }
        }
        waitFor("the check's end", 20_000) { onMain { !page.checksStillLive } }
        assertNull("gave way to the copy under the person's touch", onMain { page.copyMade.value })
        assertEquals("yes", evaluate(page.view, "String(window.kept)"))
    }

    /**
     * A live page of the app at /notes, [body] with [script], after its start page, marked kept.
     * Its computer goes while it's on screen, so it gives way to its copy, at the copy's start
     * page. [answer] answers each request the copy would once it's open.
     */
    private fun liveNotes(body: String, script: String = "", answer: (WebResourceRequest) -> WebResourceResponse? = { null }): LiveNotes {
        val app = recipes()
        val reachable = AtomicBoolean(true)
        val page = open(app, reachable = reachable::get) { request ->
            when {
                copyMade.value == null && request.url.path == "/notes" -> WebResourceResponse(
                    "text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"),
                    "<!doctype html><title>Notes</title>$body<script>$script</script>".byteInputStream(),
                )
                copyMade.value == null -> live()
                else -> answer(request)
            }
        }
        return LiveNotes(app, page, reachable)
    }

    private class LiveNotes(val app: WebApp, val page: AppPage, val reachable: AtomicBoolean) {
        /** Loads the notes page, marks it kept, and takes its computer away as it's on screen. */
        fun computerGoes() {
            waitFor("the live page") { onMain { page.hasLoadedOnce.value } }
            onMain { page.view.loadUrl("${app.startURL}notes") }
            waitFor("the live notes page") { onMain { page.hasLoadedOnce.value } && evaluate(page.view, "document.title") == "Notes" }
            evaluate(page.view, "window.kept = 'yes'")
            reachable.set(false)
            onMain { page.appeared() }
        }
    }

    /**
     * The rule as a copy opens: the page from before never runs under the copy's label or at its
     * address. Either the copy's page comes, or the live page stays, with no copy.
     */
    private fun copysPageOrLivePage(page: AppPage) = waitFor("the copy's page, or the live page with no copy") {
        val kept = evaluate(page.view, "String(window.kept)") == "yes"
        if (onMain { page.copyMade.value } == null) kept else !kept && evaluate(page.view, "document.querySelector('h1')?.textContent") == "Recipe Box"
    }

    /** What a page's script says it did, and whether the copy had opened as it did. */
    private class Probe(private val copyMade: () -> Boolean) {
        val runs: MutableList<String> = Collections.synchronizedList(mutableListOf())

        @JavascriptInterface
        fun ran(result: String) {
            runs += if (copyMade()) "$result, under the copy" else result
        }
    }

    /**
     * The live page's own `beforeunload` listener, which runs as the empty page that takes its
     * place starts to load, sets [action] off in a task of its own, since Chromium takes no
     * navigation from the listener itself, and with [repeating] again in each task after, until
     * the page goes. How many of those tasks run is WebView's to say: the empty page commits a
     * few milliseconds after the listener, and Android 10's at times takes it after the first. Each
     * run is in the live page, never under the copy's label, doesn't throw, and leaves the page
     * at [moved]. Then the copy's page comes, or the live page stays, with no copy.
     */
    private fun copysPageComes(body: String, action: String, moved: String, repeating: Boolean = false) {
        val act = "(() => { try { $action; return String(window.kept) + ' at ' + location.href.split('/').pop() } catch (e) { return 'threw ' + e } })()"
        val run = if (repeating) "const again = () => { probe.ran($act); setTimeout(again, 0) }; setTimeout(again, 0)" else "setTimeout(() => probe.ran($act), 0)"
        val notes = liveNotes(body, "addEventListener('beforeunload', () => { $run })")
        val page = notes.page
        val probe = Probe { page.copyMade.value != null }
        onMain { page.view.addJavascriptInterface(probe, "probe") }
        notes.computerGoes()
        waitFor("the live page's move as it gives way", 20_000) { probe.runs.isNotEmpty() }
        waitFor("the copy's opening") { onMain { !page.checksStillLive } }
        assertEquals(setOf("yes at $moved"), probe.runs.toSet())
        copysPageOrLivePage(page)
    }

    /** A link within the page (`#top`), followed as the page gives way to its copy. */
    @Test
    fun testTheCopysPageComesAfterAnAnchorTapAsItOpens() =
        copysPageComes("<p id='top'>Notes</p><a id='up' href='#top'>Top</a>", "document.getElementById('up').click()", "notes#top")

    /** As an anchor, a button made of `<a href="#">`. */
    @Test
    fun testTheCopysPageComesAfterAnEmptyHashLinkAsItOpens() =
        copysPageComes("<a id='up' href='#'>Menu</a>", "document.getElementById('up').click()", "notes#")

    /** As an anchor, the page's own script setting its fragment, as a hash router does. */
    @Test
    fun testTheCopysPageComesAfterAHashChangeAsItOpens() = copysPageComes("<p>Notes</p>", "location.hash = 'x'", "notes#x")

    /**
     * As a hash change as the copy opens, and again in each task after, as WebView asks for the
     * empty page and has it.
     */
    @Test
    fun testTheCopysPageComesAfterAHashChangeOnceItStarted() = copysPageComes("<p>Notes</p>", "location.hash = 'x'", "notes#x", repeating = true)

    /** The page stops loading (`window.stop()`) as it gives way to its copy. */
    @Test
    fun testTheCopysPageComesAfterTheLivePageStopsAsItOpens() = copysPageComes("<p>Notes</p>", "window.stop()", "notes")

    /**
     * The person taps where the live page's submit was as its copy's first page is on its way,
     * in an activity, which waits for the tap. Were the live page still there, the tap's
     * navigation would take the place of the copy's, and the copy would answer the form's write
     * with a 204, which commits nothing: the live page would stay at the copy's address.
     */
    @Test
    fun testTheCopysPageComesAfterAFormPostAsItOpens() {
        val asked = CountDownLatch(1)
        val tapped = CountDownLatch(1)
        val notes = liveNotes("<form method='post' action='/notes'><button style='position:fixed;inset:0;font-size:40px'>Save</button></form>") { request ->
            if (request.isForMainFrame && asked.count > 0) {
                asked.countDown()
                tapped.await(10, TimeUnit.SECONDS)
            }
            null
        }
        val page = notes.page
        composeRule.setContent { AndroidView({ page.view }, Modifier.fillMaxSize()) }
        notes.computerGoes()
        try {
            assertTrue("WebView never asked for the copy's page", asked.await(20, TimeUnit.SECONDS))
            tap(
                onMain {
                    val at = IntArray(2).also(page.view::getLocationOnScreen)
                    (at[0] + page.view.width / 2f) to (at[1] + page.view.height / 2f)
                },
            )
            // The tap's navigation starts before the copy's page is let go.
            Thread.sleep(500)
        } finally {
            tapped.countDown()
        }
        copysPageOrLivePage(page)
    }

    /**
     * A live page that holds its renderer past the wait for the empty page, as a long task of
     * its own does, keeps the copy from opening then. The empty page comes later all the same,
     * and the page from before is gone: the page loads again through the gate, which finds the
     * computer still away and opens the copy.
     */
    @Test
    fun testALivePageThatGivesWayLateLoadsAgain() {
        val notes = liveNotes("<p>Notes</p>", "addEventListener('beforeunload', () => { const end = Date.now() + 7000; while (Date.now() < end); })")
        val page = notes.page
        notes.computerGoes()
        waitFor("the copy, once the gate finds the computer away", 60_000) {
            onMain { page.copyMade.value != null && page.hasLoadedOnce.value } && evaluate(page.view, "document.querySelector('h1')?.textContent") == "Recipe Box"
        }
    }

    /**
     * The empty page commits within the wait as the copy opens, and WebView tells of its finish
     * only after the wait gave up. The copy doesn't open then, and the page loads again through
     * the gate, which finds the computer still away and opens the copy. Loading again isn't Try
     * Again: dialogs the person stopped stay stopped.
     */
    @Test
    fun testAnEmptyPageThatFinishesLateLoadsAgain() {
        val notes = liveNotes("<p>Notes</p>")
        val page = notes.page
        onMain { page.edges.quietDialogs() }
        val inner = onMain { page.view.webViewClient }
        // Every callback the page's own client takes passes through, so only the finish differs.
        val forwards = PassingOn::class.java.declaredMethods.map { it.name to it.parameterTypes.toList() }.toSet()
        val overrides = inner.javaClass.declaredMethods.filter { runCatching { WebViewClient::class.java.getMethod(it.name, *it.parameterTypes) }.isSuccess }
        assertTrue("no callbacks found", overrides.isNotEmpty())
        assertEquals("callbacks not passed on", emptyList<String>(), overrides.filter { (it.name to it.parameterTypes.toList()) !in forwards }.map { it.name })
        val holding = HoldingFinish(inner) { page.copyMade.value != null }
        onMain { page.view.webViewClient = holding }
        notes.computerGoes()
        holding.armed = true
        waitFor("the copy, once the gate finds the computer away", 60_000) {
            onMain { page.copyMade.value != null && page.hasLoadedOnce.value } && evaluate(page.view, "document.querySelector('h1')?.textContent") == "Recipe Box"
        }
        assertEquals("the copy as the empty page's finish came", false, holding.copyAsItFinished)
        assertTrue("still stopped", onMain { page.edges.quiet })
    }

    /** Passes each callback on to [inner], the page's own client. */
    private open class PassingOn(protected val inner: WebViewClient) : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = inner.shouldInterceptRequest(view, request)

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = inner.shouldOverrideUrlLoading(view, request)

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) = inner.onPageStarted(view, url, favicon)

        override fun onPageFinished(view: WebView, url: String?) = inner.onPageFinished(view, url)

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) = inner.doUpdateVisitedHistory(view, url, isReload)

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) = inner.onReceivedError(view, request, error)

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) = inner.onReceivedHttpError(view, request, response)

        override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String?, realm: String?) = inner.onReceivedHttpAuthRequest(view, handler, host, realm)

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean = inner.onRenderProcessGone(view, detail)
    }

    /**
     * Holds back the finish of the first page to commit once [armed], the empty page, until the
     * wait for it has passed and half a second more.
     */
    private class HoldingFinish(inner: WebViewClient, private val copyMade: () -> Boolean) : PassingOn(inner) {
        @Volatile
        var armed = false
        private var holding = false

        /** Whether the copy had opened as the held finish went on. */
        @Volatile
        var copyAsItFinished: Boolean? = null

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (armed) {
                armed = false
                holding = true
            }
            inner.onPageStarted(view, url, favicon)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (!holding) return inner.onPageFinished(view, url)
            holding = false
            // On the main thread's queue: a view with no window holds what's posted to it.
            Handler(Looper.getMainLooper()).postDelayed({
                copyAsItFinished = copyMade()
                inner.onPageFinished(view, url)
            }, (AppPage.CLEARING_WAIT + 500.milliseconds).inWholeMilliseconds)
        }
    }

    /**
     * As the copy opens, the placeholder is up before the empty page that takes the live page's
     * place can show: the page stops counting as loaded as the empty page starts. The empty
     * page's blank look never becomes the band's color, nor the app's remembered tint.
     */
    @Test
    fun testTheCoverIsUpBeforeTheEmptyPageStartsAsTheCopyOpens() {
        val notes = liveNotes("<p>Notes</p>")
        val page = notes.page
        val watching = WatchingTheEmptyPage(onMain { page.view.webViewClient }, page)
        onMain { page.view.webViewClient = watching }
        notes.computerGoes()
        watching.armed = true
        waitFor("the copy", 60_000) { onMain { page.copyMade.value != null && page.hasLoadedOnce.value } }
        assertEquals("the copy was made before the empty page started", false, watching.copyMadeAsItStarted)
        assertEquals("the live page showed as the empty page started", false, watching.loadedAsItStarted)
    }

    /** Whether [page] had its copy as the first page to start once [armed], the empty page, started, and whether it counted as loaded as it did. */
    private class WatchingTheEmptyPage(inner: WebViewClient, private val page: AppPage) : PassingOn(inner) {
        @Volatile
        var armed = false

        @Volatile
        var copyMadeAsItStarted: Boolean? = null

        @Volatile
        var loadedAsItStarted: Boolean? = null

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            val watching = armed
            if (watching) {
                armed = false
                copyMadeAsItStarted = page.copyMade.value != null
            }
            inner.onPageStarted(view, url, favicon)
            if (watching) loadedAsItStarted = page.hasLoadedOnce.value
        }
    }

    /** A pooled page whose app was renamed since it was made: its copy's own words name the app as it's named now. */
    @Test
    fun testACopyNamesItsAppAsItsNamedNow() {
        val notes = liveNotes("<p>Notes</p>")
        val page = notes.page
        assertSame("a new page", page, onMain { pool.page(notes.app.copy(name = "Family Recipes")) })
        notes.computerGoes()
        waitFor("the copy", 30_000) {
            onMain { page.copyMade.value != null && page.hasLoadedOnce.value } && evaluate(page.view, "document.querySelector('h1')?.textContent") == "Recipe Box"
        }
        evaluate(page.view, "fetch('/api/recipes', { method: 'POST', body: '{}' }).then(r => r.json()).then(j => window.said = j.error); 0")
        waitFor("the copy's answer") { evaluate(page.view, "window.said ?? null") != null }
        assertEquals("This is a saved copy of Family Recipes, which doesn’t save changes. Make them once Family Recipes is live again.", evaluate(page.view, "window.said"))
    }

    /** An app renamed while it's open, as an owner's rename reaches a shared app: its page takes the new name, for its copy's words. */
    @Test
    fun testAnOpenAppsPageTakesItsNewName() {
        val model = OvenlightApp.model
        val listed = onMain { model.registry.add(URI("https://renamed.tail0000.ts.net/")) }
        composeRule.setContent { OvenlightTheme { AppHostView(model, listed, onClose = {}) } }
        composeRule.waitForIdle()
        val page = onMain { model.pool.page(listed) }
        onMain { model.registry.rename(listed.id, "Family Recipes") }
        composeRule.waitForIdle()
        assertEquals("Family Recipes", onMain { page.app.name })
        val removing = onMain { model.scope.launch { model.registry.remove(listed.id) } }
        runBlocking { withTimeout(30_000) { removing.join() } }
    }

    /**
     * Dialogs the person stopped come back only as the app opens again from the launcher: not as
     * it comes back from the lock, whose root keeps what the app's screen saved, nor as its page
     * is replaced on screen (see [RendererEnds]).
     */
    @Test
    fun testOnlyAReopenFromTheLauncherTurnsStoppedDialogsBackOn() {
        val model = OvenlightApp.model
        val listed = onMain { model.registry.add(URI("https://stopped.tail0000.ts.net/")) }
        var locked by mutableStateOf(false)
        var appOpen by mutableStateOf(true)
        composeRule.setContent {
            OvenlightTheme {
                // As Root holds the launcher and the open app through the lock.
                val saved = rememberSaveableStateHolder()
                if (!locked) saved.SaveableStateProvider("root") { if (appOpen) AppHostView(model, listed, onClose = {}) }
            }
        }
        composeRule.waitForIdle()
        val page = onMain { model.pool.page(listed) }
        onMain { page.edges.quietDialogs() }
        composeRule.runOnIdle { locked = true }
        composeRule.runOnIdle { locked = false }
        composeRule.waitForIdle()
        assertTrue("an unlock keeps the stop", onMain { page.edges.quiet })
        onMain { model.pool.replace(page) }
        composeRule.waitForIdle()
        val replacement = onMain { model.pool.page(listed) }
        assertNotSame(page, replacement)
        assertTrue("so does a replacement on screen", onMain { replacement.edges.quiet })
        composeRule.runOnIdle { appOpen = false }
        composeRule.runOnIdle { appOpen = true }
        composeRule.waitForIdle()
        assertFalse("a reopen from the launcher lifts it", onMain { replacement.edges.quiet })
        val removing = onMain { model.scope.launch { model.registry.remove(listed.id) } }
        runBlocking { withTimeout(30_000) { removing.join() } }
    }

    /** Android only: an app opening is a pane, named for the app, so TalkBack says it as the launcher gives way. */
    @Test
    fun testAnOpenAppIsAPaneNamedForIt() {
        val model = OvenlightApp.model
        val listed = onMain { model.registry.add(URI("https://pane.tail0000.ts.net/")) }
        composeRule.setContent { OvenlightTheme { AppHostView(model, listed, onClose = {}) } }
        composeRule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, listed.name), useUnmergedTree = true).assertExists()
        val removing = onMain { model.scope.launch { model.registry.remove(listed.id) } }
        runBlocking { withTimeout(30_000) { removing.join() } }
    }

    /** A page that hasn't loaded is out of TalkBack's reach as well as fingers', behind its cover. */
    @Test
    fun testACoveredPageIsHiddenFromAccessibility() {
        val model = OvenlightApp.model
        val listed = onMain { model.registry.add(URI("https://covered.tail0000.ts.net/")) }
        composeRule.setContent { OvenlightTheme { AppHostView(model, listed, onClose = {}) } }
        composeRule.waitForIdle()
        val page = onMain { model.pool.page(listed) }
        assertFalse(onMain { page.hasLoadedOnce.value })
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, onMain { page.view.importantForAccessibility })
        val removing = onMain { model.scope.launch { model.registry.remove(listed.id) } }
        runBlocking { withTimeout(30_000) { removing.join() } }
    }

    /**
     * The node's screen, here its sign-in, ends the typing in the page under it: the page takes
     * no focus, not even the focus it asks for as it joins its window.
     */
    @Test
    fun testTheNodesScreenEndsTheTypingInThePageItCovers() {
        val model = OvenlightApp.model
        val listed = onMain { model.registry.add(URI("https://typing.tail0000.ts.net/")) }
        composeRule.setContent { OvenlightTheme { AppHostView(model, listed, onClose = {}) } }
        composeRule.waitForIdle()
        val page = onMain { model.pool.page(listed) }
        assertSame("the owner's node carries the page", onMain { model.nodes.owner }, page.node)
        // With owner mode off the node is idle, or with it on and no login it asks for one: either way, its sign-in.
        waitFor("the node's sign-in", 30_000) {
            onMain { NodeActionOverlay.action(model.nodes.owner.state.value, listed, model.nodes.ownerEnabled.value) } == NodeActionOverlay.Action.SignIn
        }
        composeRule.waitForIdle()
        assertTrue("the page under the node's screen takes keys", onMain { !page.view.isFocusable && !page.view.hasFocus() })
        val removing = onMain { model.scope.launch { model.registry.remove(listed.id) } }
        runBlocking { withTimeout(30_000) { removing.join() } }
    }

    /**
     * The node's screen, here its sign-in, is Ovenlight's own: as it comes over a page, the
     * page's dialog is answered once with its fallback and full screen ends, under it the page
     * raises neither and a dialog it asks for is answered at once, and once the screen goes the
     * page raises again.
     */
    @Test
    fun testThePageUnderTheNodesScreenRaisesNothing() {
        val model = OvenlightApp.model
        val listed = onMain { model.registry.add(URI("https://raises.tail0000.ts.net/")) }
        val page = onMain { model.pool.page(listed) }
        // The bare page, the app's screen with the node's over it, or nothing between the two.
        var hosted by mutableStateOf<Boolean?>(false)
        composeRule.setContent {
            when (hosted) {
                true -> OvenlightTheme { AppHostView(model, listed, onClose = {}) }
                false -> AndroidView({ context -> page.attach(context); page.view.also { (it.parent as? ViewGroup)?.removeView(it) } }, Modifier.fillMaxSize())
                null -> {}
            }
        }
        onMain { model.pool.onScreen = listed.id }
        val address = listed.startURL.toString()
        onMain { page.view.loadDataWithBaseURL(address, "<!doctype html><title>Raises</title><script>var answers = []</script><p>A page", "text/html", "utf-8", address) }
        waitFor("the page") { evaluate(page.view, "document.title") == "Raises" }
        val hidden = AtomicInteger()
        val callback = WebChromeClient.CustomViewCallback { hidden.incrementAndGet() }
        // Each confirm's answer, in order, false being its fallback.
        fun raise() = onMain {
            page.view.webChromeClient!!.onShowCustomView(View(page.view.context), callback)
            page.view.evaluateJavascript("setTimeout(() => answers.push(confirm('Delete?')))", null)
        }
        raise()
        waitFor("the page's full screen and dialog") { onMain { page.edges.fullscreen.value != null && page.edges.dialog.value != null } }

        hosted = true
        waitFor("the node's sign-in", 30_000) {
            onMain { NodeActionOverlay.action(model.nodes.owner.state.value, listed, model.nodes.ownerEnabled.value) } == NodeActionOverlay.Action.SignIn
        }
        composeRule.waitForIdle()
        waitFor("both taken away") { onMain { page.edges.fullscreen.value == null && page.edges.dialog.value == null } }
        assertEquals("full screen ended", 1, hidden.get())
        waitFor("the dialog answered with its fallback") { evaluate(page.view, "answers.join()") == "false" }
        assertTrue("the page is in front, so only the node's screen can stop it", onMain { page.edges.mayAct })
        assertFalse(onMain { page.edges.mayRaise })
        raise()
        waitFor("the dialog asked for under the screen answered with its fallback") { evaluate(page.view, "answers.join()") == "false,false" }
        assertNull("full screen over the node's screen", onMain { page.edges.fullscreen.value })
        assertNull("a dialog over the node's screen", onMain { page.edges.dialog.value })

        // Gone before the bare page is back, since the app's screen lets the page's view go as it goes.
        hosted = null
        composeRule.waitForIdle()
        hosted = false
        composeRule.waitForIdle()
        onMain { model.pool.onScreen = listed.id }
        waitFor("the page in front again") { onMain { page.edges.mayRaise } }
        raise()
        waitFor("the page's full screen and dialog once the screen goes") { onMain { page.edges.fullscreen.value != null && page.edges.dialog.value is PageEdges.Dialog.Confirm } }
        onMain { page.edges.dismiss(page.edges.dialog.value!!) }
        waitFor("that dialog answered") { evaluate(page.view, "answers.join()") == "false,false,false" }
        val removing = onMain { model.scope.launch { model.registry.remove(listed.id) } }
        runBlocking { withTimeout(30_000) { removing.join() } }
    }

    /**
     * Back under the node's screen over a page that loaded leaves the app, as the screen's own
     * Back to Apps does, and goes nowhere in the page the screen keeps.
     */
    @Test
    fun testBackUnderTheNodesScreenLeavesTheApp() {
        val model = OvenlightApp.model
        val listed = onMain { model.registry.add(URI("https://back.tail0000.ts.net/")) }
        var closed = false
        lateinit var back: OnBackPressedDispatcher
        composeRule.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            OvenlightTheme { AppHostView(model, listed, onClose = { closed = true }) }
        }
        composeRule.waitForIdle()
        val page = onMain { model.pool.page(listed) }
        waitFor("the page's view in the window") { onMain { page.view.isAttachedToWindow } }
        // Two of the app's own pages, loaded as OpenPageTests loads its page, so there's one to go back to.
        for (name in listOf("first", "second")) {
            val address = listed.startURL.resolve(name).toString()
            onMain { page.view.loadDataWithBaseURL(address, "<!doctype html><title>$name</title><p>The $name page</p>", "text/html", "utf-8", address) }
            waitFor("the $name page") { evaluate(page.view, "document.title") == name && onMain { page.hasLoadedOnce.value } }
        }
        assertTrue("somewhere to go back to in the page", onMain { page.view.canGoBack() })
        // With owner mode off the node is idle, or with it on and no login it asks for one: either way, its sign-in.
        waitFor("the node's sign-in over the page", 30_000) {
            onMain { NodeActionOverlay.action(model.nodes.owner.state.value, listed, model.nodes.ownerEnabled.value, overPage = true) } == NodeActionOverlay.Action.SignIn
        }
        composeRule.waitForIdle()
        assertTrue("the node's screen covers the page", onMain { page.hasLoadedOnce.value && !page.view.isFocusable })
        val before = onMain { page.view.url }
        composeRule.runOnUiThread { back.onBackPressed() }
        composeRule.waitForIdle()
        assertTrue("Back left the app", closed)
        // As long as a step back in the page takes to land.
        Thread.sleep(1_000)
        assertEquals("the page under the node's screen is where it was", before, onMain { page.view.url })
        assertEquals("second", evaluate(page.view, "document.title"))
        val removing = onMain { model.scope.launch { model.registry.remove(listed.id) } }
        runBlocking { withTimeout(30_000) { removing.join() } }
    }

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

    /**
     * A start page that replaces itself as it loads shows only once the page it replaced itself
     * with has loaded and drawn: while the next one is on its way, the first one's cap and the
     * backstop don't show it, what its wait read counts for nothing once the next document is on
     * screen, though that one has painted already, and nothing of the first is remembered.
     */
    @Test
    fun testAPageReplacedAsItLoadsStaysCoveredUntilTheNextOneDraws() {
        val app = recipes()
        val image = CountDownLatch(1)
        // Chromium reports no first paint for a document that started hidden, so it starts on screen.
        val inWindow = CountDownLatch(1)
        val asked = CountDownLatch(1)
        fun page(html: String) = WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), html.byteInputStream())
        val page = open(app) { request ->
            when (request.url.path) {
                "/" -> {
                    inWindow.await(5, TimeUnit.SECONDS)
                    // Nothing in it, and it goes on within its cap, so its wait is still on.
                    page("<!doctype html><title>First</title><script>addEventListener('load', () => setTimeout(() => location.replace('/next'), 300))</script>")
                }
                "/next" -> {
                    asked.countDown()
                    Thread.sleep(2_500)
                    page("<!doctype html><title>Next</title><body style='background: #0b1020'><h1>Next</h1><img src='/slow.png'>")
                }
                "/slow.png" -> {
                    image.await(10, TimeUnit.SECONDS)
                    WebResourceResponse("image/png", null, 404, "Not Found", mapOf("Cache-Control" to "no-store"), "".byteInputStream())
                }
                else -> null
            }
        }
        composeRule.setContent { AndroidView({ page.view }, Modifier.fillMaxSize()) }
        composeRule.waitForIdle()
        onMain { pool.onScreen = app.id }
        inWindow.countDown()
        assertTrue("the next page was never asked for", asked.await(10, TimeUnit.SECONDS))
        while (evaluate(page.view, "document.title") != "Next") {
            assertFalse("shown as the next page was on its way", onMain { page.hasDrawn.value })
            Thread.sleep(50)
        }
        waitFor("the next page painted") { evaluate(page.view, "document.title + performance.getEntriesByName('first-contentful-paint').length") == "Next1" }
        Thread.sleep(REVEAL_BACKSTOP_MILLIS)
        assertFalse("shown before the page on screen loaded", onMain { page.hasDrawn.value })
        image.countDown()
        waitFor("the next page shows") { onMain { page.hasDrawn.value } }
        val tint = StatusBarTint(PreferencesStore(context))
        waitFor("the next page's color is remembered") { listOf(false, true).mapNotNull { tint.background(app, it) } == listOf("#0b1020") }
    }

    /** Android only: a blank page whose navigation gets a 204 shows itself once the navigation ends. */
    @Test
    fun testAPageWhoseNavigationGetsNoPageShowsItself() {
        assertShowsOnceItsNavigationEnds("location.replace('/nowhere')") {
            WebResourceResponse("text/html", "utf-8", 204, "No Content", mapOf("Cache-Control" to "no-store"), "".byteInputStream())
        }
    }

    /** Android only: a blank page whose navigation turns out to be a download shows itself. */
    @Test
    fun testAPageWhoseNavigationIsADownloadShowsItself() {
        assertShowsOnceItsNavigationEnds("location.replace('/nowhere')") {
            WebResourceResponse("application/octet-stream", null, 200, "OK", mapOf("Content-Disposition" to "attachment; filename=\"a.bin\"", "Cache-Control" to "no-store"), "a".byteInputStream())
        }
    }

    /** Android only: a blank page that stops the navigation it started shows itself. */
    @Test
    fun testAPageThatStopsItsNavigationShowsItself() {
        assertShowsOnceItsNavigationEnds("location.replace('/nowhere'); setTimeout(() => stop(), 200)") {
            Thread.sleep(5_000)
            WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), "<title>Late</title><h1>Late</h1>".byteInputStream())
        }
    }

    /**
     * Android only: a fragment move while the page's navigation goes on leaves the page covered:
     * WebView finishes the move at once and loads on, so the page that shows is the next one.
     */
    @Test
    fun testAFragmentMoveLeavesTheNavigationCovered() {
        assertShowsOnceItsNavigationEnds("location.replace('/nowhere'); setTimeout(() => location.hash = 'x', 200)", coveredFor = 2_500L, within = 8_000L, shows = "Late") {
            Thread.sleep(3_000)
            WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), "<title>Late</title><h1>Late</h1>".byteInputStream())
        }
    }

    /**
     * A blank page whose navigation never says how it ended, here one its computer never answers,
     * stays covered as a slow page would, then shows itself once its computer's time to answer is
     * up: the cover never stays up for good.
     */
    @Test
    fun testAPageWhoseNavigationNeverEndsShowsItselfInTime() {
        val answered = CountDownLatch(1)
        try {
            assertShowsOnceItsNavigationEnds(
                "location.replace('/nowhere')", coveredFor = 5_000L,
                within = AppLoadGate.reachTimeout.inWholeMilliseconds + REVEAL_BACKSTOP_MILLIS + 2_000L,
            ) {
                answered.await(30, TimeUnit.SECONDS)
                WebResourceResponse("text/html", "utf-8", 204, "No Content", mapOf("Cache-Control" to "no-store"), "".byteInputStream())
            }
        } finally {
            answered.countDown()
        }
    }

    /**
     * A navigation answered just past the bound still ends as it would have without one: the
     * start page shows at the bound, and the page that then comes is the page's load, its look
     * read, the viewport that covers the screen among it.
     */
    @Test
    fun testAPageAnsweredPastTheBoundIsStillThePagesLoad() {
        val answered = CountDownLatch(1)
        try {
            val page = assertShowsOnceItsNavigationEnds(
                "location.replace('/nowhere')", coveredFor = 5_000L,
                within = AppLoadGate.reachTimeout.inWholeMilliseconds + REVEAL_BACKSTOP_MILLIS + 2_000L,
            ) {
                answered.await(30, TimeUnit.SECONDS)
                WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"),
                    "<!doctype html><meta name=viewport content='width=device-width, viewport-fit=cover'><title>Late</title><h1>Late</h1>".byteInputStream())
            }
            assertFalse("the start page doesn't cover the screen", onMain { page.look.value.cover })
            answered.countDown()
            waitFor("the late page") { evaluate(page.view, "document.title") == "Late" }
            waitFor("its viewport read") { onMain { page.look.value.cover } }
            assertTrue("and it shows", onMain { page.hasDrawn.value })
        } finally {
            answered.countDown()
        }
    }

    /**
     * A blank start page that, 300 ms after its load, starts a navigation [go] that [answer]
     * ends with no page: the cover stays up while it is under way, at least [coveredFor] from its
     * start, then lifts onto the start page [within] that, or onto the page titled [shows].
     */
    private fun assertShowsOnceItsNavigationEnds(go: String, coveredFor: Long = 0, within: Long = REVEAL_BACKSTOP_MILLIS * 4, shows: String = "Stub", answer: () -> WebResourceResponse): AppPage {
        val app = recipes()
        val inWindow = CountDownLatch(1)
        val asked = CountDownLatch(1)
        val page = open(app) { request ->
            when (request.url.path) {
                "/" -> {
                    inWindow.await(5, TimeUnit.SECONDS)
                    WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"),
                        "<!doctype html><title>Stub</title><script>addEventListener('load', () => setTimeout(() => { $go }, 300))</script>".byteInputStream())
                }
                "/nowhere" -> {
                    asked.countDown()
                    answer()
                }
                else -> null
            }
        }
        composeRule.setContent { AndroidView({ page.view }, Modifier.fillMaxSize()) }
        composeRule.waitForIdle()
        onMain { pool.onScreen = app.id }
        inWindow.countDown()
        assertTrue("the navigation never went", asked.await(10, TimeUnit.SECONDS))
        val went = SystemClock.elapsedRealtime()
        if (coveredFor > 0) {
            Thread.sleep(coveredFor)
            assertFalse("covered while it is under way", onMain { page.hasDrawn.value })
        }
        waitFor("the start page shows", within - (SystemClock.elapsedRealtime() - went)) { onMain { page.hasDrawn.value } }
        assertEquals("the page", shows, evaluate(page.view, "document.title"))
        return page
    }

    /** The app's page as it first shows in a dark background, and its later page in white, on screen. */
    private fun darkThenWhite(laterImage: CountDownLatch? = null): Pair<WebApp, AppPage> {
        val app = recipes()
        fun page(html: String) = WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), html.byteInputStream())
        val page = open(app) { request ->
            when (request.url.path) {
                "/" -> page("<!doctype html><title>Start</title><body style='background: #111827'><h1>Start</h1>")
                "/later" -> page("<!doctype html><title>Later</title><body style='background: #ffffff'><h1>Later</h1>" + if (laterImage != null) "<img src='/later.png'>" else "")
                "/later.png" -> {
                    laterImage?.await(30, TimeUnit.SECONDS)
                    WebResourceResponse("image/png", null, 404, "Not Found", mapOf("Cache-Control" to "no-store"), "".byteInputStream())
                }
                else -> null
            }
        }
        composeRule.setContent { AndroidView({ page.view }, Modifier.fillMaxSize()) }
        waitFor("the start page shows") { onMain { page.hasDrawn.value } }
        return app to page
    }

    /** What is remembered for [app], in either appearance. */
    private fun remembered(app: WebApp) = StatusBarTint(PreferencesStore(context)).let { tint -> listOf(false, true).mapNotNull { tint.background(app, it) } }

    /**
     * The next open starts in the colors the page first showed in: what is remembered comes from
     * the reading as it shows and the one a second later, never from a later page. One gone on
     * to within that second keeps the start page's color: the second reading counts only while
     * the page that showed is still the one showing, here with the later page still loading as
     * that second ends.
     */
    @Test
    fun testOnlyTheRevealsReadingsAreRemembered() {
        val image = CountDownLatch(1)
        try {
            val (app, page) = darkThenWhite(laterImage = image)
            onMain { page.view.loadUrl("${app.startURL}later") }
            waitFor("the later page") { evaluate(page.view, "document.title") == "Later" }
            Thread.sleep(LOOK_SETTLES_MILLIS + 500)
            assertEquals("still the start page's", listOf("#111827"), remembered(app))
            image.countDown()
            waitFor("the later page's white") { onMain { page.look.value.background?.let(StatusBarTint::opaqueHex) } == "#ffffff" }
            Thread.sleep(LOOK_SETTLES_MILLIS + 500)
            assertEquals("and after it loads", listOf("#111827"), remembered(app))
        } finally {
            image.countDown()
        }
    }

    /** A box on screen that shows one page at a time ([show]), as each open of an app has a page of its own. */
    private fun pageBox(): FrameLayout {
        lateinit var box: FrameLayout
        composeRule.setContent { AndroidView({ FrameLayout(it).also { frame -> box = frame } }, Modifier.fillMaxSize()) }
        composeRule.waitForIdle()
        return box
    }

    /** As AppHostView shows a page: in the activity, and on screen, which a page out of it never draws. */
    private fun FrameLayout.show(page: AppPage) = onMain {
        removeAllViews()
        (page.view.parent as? ViewGroup)?.removeView(page.view)
        page.attach(context)
        addView(page.view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        pool.onScreen = null
        pool.onScreen = page.app.id
    }

    /** The color on screen at ([x], [y]) of [view], as fractions of its width and height. */
    private fun drawnAt(view: View, x: Float, y: Float): String {
        val shot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        val at = IntArray(2)
        val (width, height) = onMain { view.getLocationOnScreen(at); view.width to view.height }
        assertTrue("the view has a size", width > 0 && height > 0)
        return "#%06x".format(shot.getPixel(at[0] + (width * x).toInt(), at[1] + (height * y).toInt()) and 0xffffff)
    }

    /**
     * A later open of a page with content from the start, no background and no color scheme,
     * dark only by its script after load, waits for the script to paint the remembered color and
     * shows on it, or shows on its own white at the cap. So does one that declares `light dark` on
     * a light phone, since the scheme it uses there is light: the web view is never painted in
     * the remembered color to stand in for the page.
     */
    @Test
    fun testALaterOpenOfAPageThatPaintsNothingYetWaitsForItsRememberedColor() {
        val app = recipes()
        val dark = "#14213d"
        fun html(head: String, after: Int) = "<!doctype html>$head<title>Late</title><body style='margin: 0'><p>Late</p>" +
            "<script>addEventListener('load', () => setTimeout(() => document.body.style.background = '$dark', $after))</script>"
        val pages = listOf(
            "no scheme" to html("", 200),
            "light dark" to html("<meta name=color-scheme content='light dark'>", 200),
            "no scheme, dark past the cap" to html("", 3000),
        )
        val box = pageBox()
        for ((name, body) in pages) {
            onMain {
                box.removeAllViews()
                pool.discard(app.id)
                StatusBarTint(PreferencesStore(context)).rememberBackground(dark, app, dark = false)
            }
            val page = open(app) { request ->
                if (request.url.path == "/") WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), body.byteInputStream()) else null
            }
            box.show(page)
            waitFor("$name shows") { onMain { page.hasDrawn.value } }
            val painted = "getComputedStyle(document.body).backgroundColor"
            if (name == "no scheme") assertFalse("a light phone", evaluate(page.view, "matchMedia('(prefers-color-scheme: dark)').matches").toBoolean())
            if (name.endsWith("past the cap")) {
                assertEquals("$name shown before its script paints it", "rgba(0, 0, 0, 0)", evaluate(page.view, painted))
                assertEquals("$name on its own white", "#ffffff", drawnAt(page.view, 0.5f, 0.75f))
                assertEquals("$name still unpainted as it was taken", "rgba(0, 0, 0, 0)", evaluate(page.view, painted))
            } else {
                assertEquals("$name waited for its script", "rgb(20, 33, 61)", evaluate(page.view, painted))
                // The frame the reveal waited for is on its way to the screen.
                var seen = ""
                try {
                    waitFor("$name on the remembered color", millis = 3_000) { drawnAt(page.view, 0.5f, 0.75f).also { seen = it } == dark }
                } catch (e: AssertionError) {
                    throw AssertionError("${e.message}: $seen")
                }
            }
        }
    }

    /**
     * Where a page paints nothing, the look reads the canvas as WebView draws it: the web view's
     * own white, which Ovenlight never changes ([AppPage.remembered]), where the page's scheme is
     * light, and Chromium's dark one where it is dark, a meta's keywords matched in any case. Here on a light phone, each page in a view of its own: a later load in the same view
     * can keep the last document's canvas on screen.
     */
    @Test
    fun testAnUnpaintedMiddleReadsAsTheCanvasWebViewDraws() {
        val white = PageLook.LIGHT_CANVAS
        val pages = listOf(
            "" to white,
            "<meta name=color-scheme content='light dark'>" to white,
            "<meta name=color-scheme content=light>" to white,
            "<meta name=color-scheme content=dark>" to PageLook.DARK_CANVAS,
            "<meta name=color-scheme content='Dark'>" to PageLook.DARK_CANVAS,
            "<style>:root { color-scheme: dark }</style>" to PageLook.DARK_CANVAS,
        )
        lateinit var box: FrameLayout
        composeRule.setContent { AndroidView({ FrameLayout(it).also { frame -> box = frame } }, Modifier.fillMaxSize()) }
        composeRule.waitForIdle()
        for ((head, drawn) in pages) {
            val view = onMain {
                box.removeAllViews()
                WebView(box.context).also {
                    WebViewSetup.configure(it)
                    box.addView(it, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    // Text that reads on either canvas, so the reading of the canvas stands.
                    it.loadDataWithBaseURL("https://canvas.example.invalid/", "<!doctype html>$head<title>Bare</title><body style='margin: 0; color: #808080'><p>Bare", "text/html", "utf-8", null)
                }
            }
            try {
                // The view's own color shows before the page loads too.
                waitFor("${head.ifEmpty { "no scheme" }} loads") { evaluate(view, "document.title + ' ' + document.readyState") == "Bare complete" }
                if (head == "") assertFalse("a light phone", evaluate(view, "matchMedia('(prefers-color-scheme: dark)').matches").toBoolean())
                var seen = "no screenshot"
                try {
                    waitFor("${head.ifEmpty { "no scheme" }} drawn on its canvas") {
                        val shot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return@waitFor false
                        val at = IntArray(2)
                        val (width, height) = onMain { view.getLocationOnScreen(at); view.width to view.height }
                        seen = "#%06x".format(shot.getPixel(at[0] + width / 2, at[1] + height * 3 / 4) and 0xffffff)
                        seen == drawn
                    }
                } catch (e: AssertionError) {
                    throw AssertionError("${e.message}: $seen")
                }
                assertEquals("${head.ifEmpty { "no scheme" }} read as what's drawn", drawn, PageLook.read(evaluate(view, PageLook.script))?.background)
            } finally {
                onMain { box.removeAllViews(); view.destroy() }
            }
        }
    }

    /**
     * A later open never changes the color a page's unpainted area is drawn in: a bare page whose
     * middle is a dark panel over half the screen, with dark text on the canvas above and below
     * it, remembers the panel's color, and on its next open the page around the panel is still
     * the white it first showed on. So is a second document in the same view, plain text.
     */
    @Test
    fun testALaterOpenNeverChangesTheColorAPagesUnpaintedAreaIsDrawnIn() {
        val app = recipes()
        val panel = "#1f2937"
        val html = "<!doctype html><title>Bare</title><body style='margin: 0'><p style='margin: 0'>Above</p>" +
            "<div style='position: fixed; left: 0; right: 0; top: 20vh; height: 60vh; background: $panel'></div>" +
            "<p style='position: fixed; bottom: 0; margin: 0'>Below</p>"
        val answer: AppPage.(WebResourceRequest) -> WebResourceResponse? = { request ->
            if (request.url.path == "/") WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), html.byteInputStream()) else null
        }
        val box = pageBox()
        val first = open(app, answers = answer)
        box.show(first)
        waitFor("the first open shows") { onMain { first.hasDrawn.value } }
        assertFalse("a light phone", evaluate(first.view, "matchMedia('(prefers-color-scheme: dark)').matches").toBoolean())
        Thread.sleep(LOOK_SETTLES_MILLIS + 500)
        val stored = StatusBarTint(PreferencesStore(context)).background(app, dark = false)
        assertEquals("the panel's color remembered", panel, stored)
        // Clear of the text, under the panel, and the panel itself, which shows the page is on screen.
        assertEquals("the first open on white", "#ffffff", drawnAt(first.view, 0.95f, 0.9f))
        assertEquals("the panel", panel, drawnAt(first.view, 0.5f, 0.5f))
        onMain { box.removeAllViews(); pool.discard(app.id) }
        val later = open(app) { request ->
            when (request.url.path) {
                "/" -> answer(request)
                "/export" -> WebResourceResponse("text/plain", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), "Exported".byteInputStream())
                else -> null
            }
        }
        box.show(later)
        waitFor("the later open shows") { onMain { later.hasDrawn.value } }
        Thread.sleep(LOOK_SETTLES_MILLIS + 500)
        assertEquals("the later open's unpainted area", "#ffffff", drawnAt(later.view, 0.95f, 0.9f))
        evaluate(later.view, "location.href = '/export'")
        waitFor("the second document loads") { evaluate(later.view, "document.contentType + ' ' + document.readyState") == "text/plain complete" }
        Thread.sleep(500)
        assertEquals("the second document's unpainted area", "#ffffff", drawnAt(later.view, 0.95f, 0.9f))
    }

    /**
     * A load's reading that lands once the next document has started, as a page that sends
     * itself on at load can have it, never shows the next one: on a later open, that one shows
     * only once its own reading finds the remembered color, though the first page painted it.
     * The first page's own bookkeeping still counts: as a notification's tapped page, it is no
     * longer pinned to its node. It moves on by location.href, since after location.replace the
     * next page's history item keeps the first one's original URL, and its own finish ends the tap.
     */
    @Test
    fun testALoadsReadingThatLandsAfterTheNextDocumentStartsNeverShowsIt() {
        val app = recipes()
        val dark = "#14213d"
        onMain { StatusBarTint(PreferencesStore(context)).rememberBackground(dark, app, dark = false) }
        var first: (() -> Unit)? = null
        val readings = CopyOnWriteArrayList<String>()
        val nodes = CopyOnWriteArrayList<String?>()
        fun html(body: String) = WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), body.byteInputStream())
        // The first page's reading is held until the next page's comes, and lands after it.
        val page = open(app, then = {
            open(app.startURL.toString(), "n1")
            testHoldsAtLoad = { release ->
                readings += view.url?.toUri()?.path.orEmpty()
                val held = first
                if (held == null) first = release else { release(); held() }
                if (held != null) testHoldsAtLoad = null
            }
        }) { request ->
            if (request.url.path == "/") nodes += request.requestHeaders.entries.firstOrNull { it.key.equals(AppPage.NODE_HEADER, ignoreCase = true) }?.value
            when (request.url.path) {
                "/" -> html("<!doctype html><title>First</title><body style='background: $dark'><button>First</button>" +
                    "<script>addEventListener('load', () => setTimeout(() => location.href = '/next', 300))</script>")
                "/next" -> html("<!doctype html><title>Next</title><body><p>Next</p>" +
                    "<script>addEventListener('load', () => setTimeout(() => document.body.style.background = '$dark', 300))</script>")
                else -> null
            }
        }
        val shownOn = ArrayBlockingQueue<String>(1)
        val watch = onMain {
            OvenlightApp.model.scope.launch {
                page.hasDrawn.first { it }
                page.view.evaluateJavascript("document.title + ' ' + getComputedStyle(document.body).backgroundColor") { shownOn.offer(it) }
            }
        }
        pageBox().show(page)
        try {
            val shown = shownOn.poll(10, TimeUnit.SECONDS)
            assertEquals("the readings, the first held until the next one's came", listOf("/", "/next"), readings.toList())
            assertEquals("what showed", "\"Next rgb(20, 33, 61)\"", shown)
            onMain { page.loadStart() }
            waitFor("the first page again") { nodes.size == 2 }
            assertEquals("the node each load of the tapped page named", listOf("n1", null), nodes.toList())
        } finally {
            onMain { watch.cancel() }
        }
    }

    /**
     * Nothing is remembered for an app once it has gone, as it is removed or left, though its
     * page was still watching its look: no reading writes its colors back after they're forgotten.
     */
    @Test
    fun testAnAppRemovedAsItsColorsAreReadLeavesNoColors() {
        val (app, _) = darkThenWhite()
        assertEquals("as it shows", listOf("#111827"), remembered(app))
        // As the registry removes it: its page goes, then what was remembered.
        onMain {
            pool.discard(app.id)
            StatusBarTint(PreferencesStore(context)).forget(app)
        }
        Thread.sleep(LOOK_SETTLES_MILLIS + 500)
        assertEquals(emptyList<String>(), remembered(app))
        assertEquals("nor its header", emptyList<String>(), StatusBarTint(PreferencesStore(context)).let { tint -> listOf(false, true).mapNotNull { tint.color(app, it) } })
    }

    /**
     * A page that loads out of its window, as a share's does before its app opens, shows only
     * once it has drawn in it: until then a reopen would find nothing drawn under no cover.
     */
    @Test
    fun testAPageLoadedOutOfItsWindowShowsOnceItHasDrawnInOne() {
        val app = recipes()
        val page = open(app) { live() }
        waitFor("the page loaded") { onMain { page.hasLoadedOnce.value } }
        Thread.sleep(REVEAL_BACKSTOP_MILLIS + 500)
        assertFalse("shown out of its window", onMain { page.hasDrawn.value })
        composeRule.setContent { AndroidView({ page.view }, Modifier.fillMaxSize()) }
        waitFor("the page shows in its window") { onMain { page.hasDrawn.value } }
    }

    /**
     * A warm reopen, the page taken out of its window and put back, shows it straight away: it
     * never goes back under the cover.
     */
    @Test
    fun testAWarmReopenNeverCoversThePage() {
        val app = recipes()
        val page = open(app) { live() }
        var inWindow by mutableStateOf(true)
        composeRule.setContent { if (inWindow) AndroidView({ page.view }, Modifier.fillMaxSize()) }
        waitFor("the page shows") { onMain { page.hasDrawn.value } }
        val covered = AtomicBoolean(false)
        val watch = onMain { OvenlightApp.model.scope.launch { page.hasDrawn.collect { if (!it) covered.set(true) } } }
        composeRule.runOnIdle { inWindow = false }
        composeRule.waitForIdle()
        assertFalse("out of its window", onMain { page.view.isAttachedToWindow })
        Thread.sleep(300)
        composeRule.runOnIdle { inWindow = true }
        composeRule.waitForIdle()
        Thread.sleep(REVEAL_BACKSTOP_MILLIS + 500)
        onMain { watch.cancel() }
        assertFalse("the reopened page went back under the cover", covered.get())
    }
}
