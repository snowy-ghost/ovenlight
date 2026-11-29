package com.snowyghost.ovenlight

import android.app.KeyguardManager
import android.content.Context
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.webkit.ProfileStore
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.File
import java.net.URI
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A web view as an app's page shows its copy: a profile of its own, every request through the
 * proxy, and the copy's [server] answering in its interceptor, as AppPage's does.
 */
private class Browser(private val context: Context) {
    private val profile = "keep-warm-test-${UUID.randomUUID()}"
    val view: WebView

    /** The copy open at the app's address; null once it goes back to the computer. */
    @Volatile
    var server: CopyServer? = null

    /** Pages at other addresses, answered as an ordinary server would, without no-store. */
    val pages = mutableMapOf<String, String>()

    private var finished: CompletableFuture<String?>? = null

    init {
        view = onMain {
            ProfileStore.getInstance().getOrCreateProfile(profile)
            WebView(context).also { view ->
                WebViewCompat.setProfile(view, profile)
                WebViewSetup.configure(view)
                view.webViewClient = object : TestWebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        pages[request.url.toString()]?.let { return WebResourceResponse("text/html", "utf-8", it.byteInputStream()) }
                        return server?.answer(request)
                    }

                    override fun onPageFinished(view: WebView, url: String?) {
                        finished?.complete(null)
                    }

                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                        if (request.isForMainFrame) finished?.complete("${error.errorCode} ${error.description}")
                    }
                }
            }
        }
    }

    fun close() {
        onMain { view.destroy() }
        ProfileDeletions.enqueue(context, profile)
    }

    /** Loads [url]: null once it finished, else what failed. */
    fun load(url: String, seconds: Long = 20): String? {
        val done = CompletableFuture<String?>()
        onMain {
            finished = done
            view.loadUrl(url)
        }
        return runCatching { done.get(seconds, TimeUnit.SECONDS) }.getOrElse { "timed out" }
    }

    /**
     * Replaces the page with an empty one at its own address, as AppPage does before its copy
     * hands over to the live app: the copy answers it while leaving, and the address loses its
     * fragment first, since WebView adds a history entry for a load that drops one.
     */
    fun clear(): String? {
        server!!.leaving = true
        evaluate(view, "history.replaceState(history.state, '', location.pathname + location.search)")
        return load(AppPage.withoutFragment(onMain { view.url }!!))
    }

    /** Runs [script] as the body of an async function, and returns what it returns, as a string. */
    fun run(script: String): String? {
        val key = "result${UUID.randomUUID().toString().replace("-", "")}"
        evaluate(view, "(async () => { $script })().then(v => window.$key = { v: String(v) }, e => window.$key = { v: 'threw ' + e }); 0")
        waitFor("$script to finish") { evaluate(view, "window.$key === undefined ? null : 'done'") == "done" }
        return evaluate(view, "window.$key.v")
    }

    /** How many pages back history goes. */
    val back: Int get() = onMain { view.copyBackForwardList().currentIndex }
}

/** A copy answered in a real web view, as an app shows it, with a proxy in the node's place. */
@RunWith(AndroidJUnit4::class)
class KeepWarmWebTests {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var node: FakeNodeProxy
    private val browsers = mutableListOf<Browser>()
    private val roots = mutableListOf<File>()
    private val refusals = AtomicInteger()

    @Before
    fun setUp() {
        webViewReady()
        node = FakeNodeProxy()
        val set = CountDownLatch(1)
        onMain { WebViewSetup.overrideProxy(context, "http://${node.address}") { set.countDown() } }
        assertTrue(set.await(5, TimeUnit.SECONDS))
    }

    @After
    fun tearDown() {
        browsers.forEach { it.close() }
        val set = CountDownLatch(1)
        onMain { WebViewSetup.overrideProxy(context, "http://${TailnetCore.proxyAddress}") { set.countDown() } }
        set.await(5, TimeUnit.SECONDS)
        node.close()
        roots.forEach { it.deleteRecursively() }
    }

    private fun makeBrowser(server: CopyServer? = null) = Browser(context).also { it.server = server; browsers += it }

    private fun showCopy(answers: List<Answer> = recipeBox): CopyServer {
        val root = File(context.cacheDir, "copies-${UUID.randomUUID()}").also(roots::add)
        val store = CopyStore(root, KeySeal.random())
        val copy = store.copy(saveCopy(answers, store))!!
        return CopyServer(CopyResponder(appHost, "Recipe Box", "/", copy)) { refusals.incrementAndGet() }
    }

    /** Where each CONNECT that reached the node was going. */
    private val connected get() = node.connects.map { it.split(' ')[1] }

    @Test
    fun testTheCopyOpensAtTheAppsOwnAddress() {
        val browser = makeBrowser(showCopy())
        assertNull(browser.load("https://$appHost/"))
        val result = browser.run(
            """
            const recipes = await (await fetch('/api/recipes?sort=new')).text();
            const save = await fetch('/api/recipes', { method: 'POST', body: '{}' });
            const whoami = await (await fetch('/__ovenlight/whoami')).json();
            localStorage.setItem('kept', 'yes');
            return JSON.stringify({ origin: location.origin, secure: isSecureContext, uuid: typeof crypto.randomUUID,
                color: getComputedStyle(document.querySelector('h1')).color, recipes, save: save.status,
                saveCode: save.headers.get('Ovenlight-Error'), copyAt: whoami.copy.at, kept: localStorage.getItem('kept') });
            """,
        )
        val json = JSONObject(result!!)
        assertEquals("https://$appHost", json.getString("origin"))
        assertTrue(json.getBoolean("secure"))
        assertEquals("function", json.getString("uuid"))
        assertEquals("the stylesheet came from the copy", "rgb(1, 2, 3)", json.getString("color"))
        assertEquals("""[{"name":"Soup"}]""", json.getString("recipes"))
        assertEquals(503, json.getInt("save"))
        assertEquals("read_only", json.getString("saveCode"))
        assertEquals("2026-10-11T14:02:07Z", json.getString("copyAt"))
        assertEquals("yes", json.getString("kept"))
        assertTrue("nothing went to the node: ${node.requests}", node.requests.isEmpty())
    }

    /** A form's change leaves the page as it was, with what was typed, and nothing in history to send again, and the copy says it turned one down. */
    @Test
    fun testAFormsChangeStaysOnItsPage() {
        val browser = makeBrowser(showCopy())
        assertNull(browser.load("https://$appHost/"))
        browser.run(
            """
            document.body.insertAdjacentHTML('beforeend', '<form method="post" action="/recipes"><input name="name" value="Stew"></form>');
            window.stayed = 'yes';
            document.querySelector('form').submit();
            """,
        )
        waitFor("the refusal", 3_000) { refusals.get() > 0 }
        Thread.sleep(500)
        val page = browser.run("return JSON.stringify({ stayed: window.stayed ?? null, name: document.querySelector('input').value, path: location.pathname })")
        assertEquals(1, refusals.get())
        assertEquals("""{"stayed":"yes","name":"Stew","path":"/"}""", page)
        assertEquals("nothing waits in history", 0, browser.back)
    }

    /** Back to the computer: the app's next load goes through the node, not the copy. */
    @Test
    fun testLeavingTheCopyClosesItsConnections() {
        val browser = makeBrowser(showCopy())
        assertNull(browser.load("https://$appHost/"))
        browser.server = null
        assertNotNull("the node refuses, as when the computer is away", browser.load("https://$appHost/"))
        assertFalse(connected.isEmpty())
        assertEquals(setOf("$appHost:443"), connected.toSet())
    }

    /**
     * Going live, the copy's page goes before its address does. A page that keeps trying a save
     * again lands it on the computer once the address goes back under it. Replaced by an empty
     * page first, it sends its tries only to the copy, and nothing comes after.
     */
    @Test
    fun testTheCopysPageGoesBeforeItsAddress() {
        val server = showCopy()
        val browser = makeBrowser(server)
        fun openRetrying() {
            assertNull(browser.load("https://$appHost/"))
            val before = refusals.get()
            browser.run("setInterval(() => fetch('/api/recipes', { method: 'POST', body: '{}' }).catch(() => {}), 50)")
            waitFor("the page to try its save again", 3_000) { refusals.get() > before }
        }

        openRetrying()
        browser.server = null
        waitFor("the page left in place to reach the computer", 2_000) { node.connects.isNotEmpty() }

        browser.server = server
        openRetrying()
        val history = browser.back
        val reached = node.connects.size
        assertNull(browser.clear())
        browser.server = null
        Thread.sleep(1_000)
        assertEquals("nothing reached the computer: ${node.connects}", reached, node.connects.size)
        assertEquals("the empty page keeps the address", "https://$appHost/", onMain { browser.view.url })
        assertEquals("and adds nothing to history", history, browser.back)
    }

    /**
     * What the copy's page sends as it goes, on `pagehide`, outlives it: a beacon and a keepalive
     * fetch reach the copy as the next page replaces it. Leaving, the copy turns them away
     * without a word, so they count as no change the person made, and go nowhere else.
     */
    @Test
    fun testWhatTheCopysPageSendsAsItGoesIsHeldBack() {
        val server = showCopy()
        val browser = makeBrowser(server)
        fun sentAsItGoes(leaving: Boolean): Int {
            server.leaving = false
            assertNull(browser.load("https://$appHost/"))
            browser.run(
                """
                addEventListener('pagehide', () => {
                    navigator.sendBeacon('/api/recipes', '{}');
                    fetch('/api/recipes', { method: 'POST', body: '{}', keepalive: true });
                });
                """,
            )
            val before = refusals.get()
            assertNull(if (leaving) browser.clear() else browser.load("https://$appHost/"))
            Thread.sleep(1_000)
            return refusals.get() - before
        }
        assertTrue("they reach the copy as its page goes", sentAsItGoes(leaving = false) > 0)
        assertEquals(0, sentAsItGoes(leaving = true))
        assertTrue("nothing went to the node: ${node.requests}", node.requests.isEmpty())
    }

    /**
     * Back to a page of the copy loads it again, never from the back-forward cache, where its
     * scripts would wake on the live app once the address goes back. A page without no-store
     * does come back from the cache, which WebView keeps only when asked.
     */
    @Test
    fun testCopyPagesStayOutOfTheBackForwardCache() {
        assumeTrue("WebView without a back-forward cache", WebViewFeature.isFeatureSupported(WebViewFeature.BACK_FORWARD_CACHE))
        val browser = makeBrowser(showCopy(recipeBox + Answer("/list", headers = mapOf("Content-Type" to "text/html"), body = "<h1>List</h1>")))
        browser.pages["https://plain.example.test/a"] = "<h1>A</h1>"
        browser.pages["https://plain.example.test/b"] = "<h1>B</h1>"
        onMain { WebSettingsCompat.setBackForwardCacheEnabled(browser.view.settings, true) }
        fun restored(first: String, second: String): Boolean {
            assertNull(browser.load(first))
            browser.run("window.kept = 'yes'")
            assertNull(browser.load(second))
            onMain { browser.view.goBack() }
            Thread.sleep(1_500)
            return browser.run("return String(window.kept)") == "yes"
        }
        assertFalse(restored("https://$appHost/", "https://$appHost/list"))
        assertTrue("the cache is on", restored("https://plain.example.test/a", "https://plain.example.test/b"))
    }

    /**
     * Android only: what Chromium sends raw, which java.net.URI refuses, finds the answer the
     * connector recorded for it.
     */
    @Test
    fun testRawCharactersFindTheirAnswers() {
        val held = recipeBox + listOf(
            Answer("/api/items?filter={%22done%22:false}", headers = mapOf("Content-Type" to "application/json"), body = "[1]"),
            Answer("/a%7Cb", headers = mapOf("Content-Type" to "text/plain"), body = "piped"),
        )
        val browser = makeBrowser(showCopy(held))
        assertNull(browser.load("https://$appHost/"))
        val result = browser.run(
            """
            const items = await (await fetch('/api/items?filter={"done":false}')).text();
            const piped = await (await fetch('/a|b')).text();
            return items + ' ' + piped;
            """,
        )
        assertEquals("[1] piped", result)
        assertTrue("nothing went to the node: ${node.requests}", node.requests.isEmpty())
    }

    /**
     * A view the pool drops while it shows its copy: its page stops with it, and once the
     * address goes back, after [KeepWarm.drain], nothing it tried, a save, a form or a page,
     * goes out.
     */
    @Test
    fun testADroppedCopysPageLoadsNothing() {
        val browser = makeBrowser(showCopy())
        assertNull(browser.load("https://$appHost/"))
        browser.run(
            """
            setInterval(() => fetch('/api/recipes', { method: 'POST', body: '{}' }).catch(() => {}), 50);
            document.body.insertAdjacentHTML('beforeend', '<form method="post" action="/recipes"></form>');
            setTimeout(() => document.querySelector('form').submit(), 100);
            setTimeout(() => location.assign('/next'), 300);
            """,
        )
        browsers -= browser
        browser.close()
        browser.server = null
        Thread.sleep(KeepWarm.drain.inWholeMilliseconds)
        val reached = node.requests.size
        Thread.sleep(1_000)
        assertEquals("reached the computer: ${node.requests}", reached, node.requests.size)
    }
}

/** A page someone is typing in keeps its place over a copy: the check sees a field with focus in the page, in a web component, and in a frame. */
@RunWith(AndroidJUnit4::class)
class TypingTests {
    @Test
    fun testSeesFieldsInComponentsAndFrames() {
        webViewReady()
        val view = onMain {
            WebView(ApplicationProvider.getApplicationContext()).also { view ->
                WebViewSetup.configure(view)
                view.webViewClient = TestWebViewClient()
            }
        }
        try {
            val html = """
                <input id="text"><button id="button">Go</button><div id="host"></div>
                <iframe id="frame" srcdoc="<textarea id='inner'></textarea>"></iframe>
                <script>document.getElementById('host').attachShadow({ mode: 'open' }).innerHTML = '<input id="shadowed">'</script>
            """.trimIndent()
            onMain { view.loadDataWithBaseURL("https://example.com/", html, "text/html", "utf-8", null) }
            waitFor("the page") { evaluate(view, "String(document.readyState === 'complete' && !!document.getElementById('frame').contentDocument?.getElementById('inner'))") == "true" }
            fun typing(after: String): Boolean {
                evaluate(view, "$after; 0")
                return evaluate(view, AppPage.actingScript) == "true"
            }
            assertFalse(typing("document.activeElement?.blur()"))
            assertTrue(typing("document.getElementById('text').focus()"))
            assertFalse(typing("document.getElementById('button').focus()"))
            assertTrue(typing("document.getElementById('host').shadowRoot.getElementById('shadowed').focus()"))
            assertTrue(typing("document.getElementById('frame').contentDocument.getElementById('inner').focus()"))
        } finally {
            onMain { view.destroy() }
        }
    }

    /**
     * The hold over a copy ([AppPage.typingScript]), row by row as the B12-1 table has it, with
     * no touch: each page is built by script and focused, then asked as the hold asks. Try again
     * and a touch are pinned by WebViewPoolTests' `testTryAgainGoesLiveWhileTyping` and
     * `testCopyWaitsWhileTypingBeforeGoingLive`.
     */
    @Test
    fun testTheHoldFollowsItsTable() {
        webViewReady()
        val view = onMain {
            WebView(ApplicationProvider.getApplicationContext()).also { view ->
                WebViewSetup.configure(view)
                view.webViewClient = TestWebViewClient()
            }
        }
        try {
            // Waits for an element of this page, since the view's first empty document is complete too, with no body.
            onMain { view.loadDataWithBaseURL("https://example.com/", """<body id="page"></body>""", "text/html", "utf-8", null) }
            waitFor("the page") { evaluate(view, "String(document.readyState === 'complete' && !!document.getElementById('page'))") == "true" }
            // Each page starts empty; it answers whether focus landed where its row says.
            val start = """
                document.activeElement?.blur();
                document.body.innerHTML = '';
                const put = html => document.body.insertAdjacentHTML('beforeend', html);
                const byId = id => document.getElementById(id);
                const focused = f => { f.focus(); return document.activeElement === f; };
                const frame = (srcdoc, sandboxed) => new Promise(done => {
                    const f = document.createElement('iframe');
                    if (sandboxed) f.setAttribute('sandbox', '');
                    f.srcdoc = srcdoc;
                    f.onload = () => done(f);
                    document.body.append(f);
                });
                const inFrame = (f, id) => {
                    const field = f.contentDocument.getElementById(id);
                    field.focus();
                    return document.activeElement === f && f.contentDocument.activeElement === field;
                };
                const component = (html, mode) => {
                    const host = document.createElement('div');
                    document.body.append(host);
                    const root = host.attachShadow({ mode: mode ?? 'open' });
                    root.innerHTML = html;
                    return { host, root };
                };
                const inComponent = (c, id) => {
                    const field = c.root.getElementById(id);
                    field.focus();
                    return document.activeElement === c.host && c.root.activeElement === field;
                };
            """.trimIndent()
            // A page's script may wait on a frame, so it answers through the window.
            fun took(page: String): String? {
                evaluate(view, "window.ovenlightTook = undefined; (async () => {\n$start\n$page\n})().then(r => window.ovenlightTook = String(r), e => window.ovenlightTook = String(e)); 0")
                var answer: String? = null
                waitFor("the page's answer") { evaluate(view, "String(window.ovenlightTook)").also { answer = it } != "undefined" }
                return answer
            }
            fun row(name: String, holds: Boolean, vararg pages: String) = Triple(name, holds, pages.toList())
            val milk = """put('<input value="milk">');"""
            val rows = listOf(
                row("noFocus", false, "$milk return document.activeElement === document.body;"),
                row(
                    "nonTextFocus", false,
                    *listOf("""<button id="x">Save</button>""", """<input id="x" type="checkbox">""", """<input id="x" type="radio">""", """<select id="x"><option>One</option></select>""")
                        .map { "$milk put('$it'); return focused(byId('x'));" }.toTypedArray(),
                ),
                row("pageFocusedEmpty", false, """put('<input id="a">'); return focused(byId('a'));"""),
                row("focusedWithText", true, """put('<input id="a" value="milk">'); return focused(byId('a'));"""),
                row(
                    "twoFieldsOneFilled", true,
                    """put('<input value="milk"><input id="b">'); return focused(byId('b'));""",
                    """put('<input type="number" value="12"><input id="b">'); return focused(byId('b'));""",
                ),
                row("textareaEmptyBesideText", true, """$milk put('<textarea id="b"></textarea>'); return focused(byId('b'));"""),
                row("textareaWithText", true, """put('<textarea id="a">Buy milk</textarea>'); return focused(byId('a'));"""),
                row("spacesOnly", false, """put('<input id="a" value="   ">'); return focused(byId('a'));"""),
                row("spacesOnlyElsewhere", false, """put('<input value="   "><input id="b">'); return focused(byId('b'));"""),
                row(
                    "numberPartial", true,
                    """
                        put('<input id="a" type="number">');
                        const a = byId('a');
                        if (!focused(a)) return false;
                        document.execCommand('insertText', false, '-');
                        return a.value === '' && a.validity.badInput;
                    """.trimIndent(),
                ),
                row("contentEditableWithText", true, """put('<div id="a" contenteditable>Buy milk</div>'); return focused(byId('a'));"""),
                row("contentEditableEmpty", false, """put('<div id="a" contenteditable></div>'); return focused(byId('a'));"""),
                row("contentEditableEmptyBesideInput", true, """$milk put('<div id="b" contenteditable></div>'); return focused(byId('b'));"""),
                row("otherContentEditableText", true, """put('<div contenteditable>The note</div><input id="b">'); return focused(byId('b'));"""),
                row("blockEditorNewBlock", true, """put('<div><div contenteditable>First paragraph</div><div id="b" contenteditable></div></div>'); return focused(byId('b'));"""),
                row("inputInContentEditable", true, """put('<div contenteditable><input id="a" value="milk"></div>'); return focused(byId('a'));"""),
                row("frameFieldBesideFrameText", true, """return inFrame(await frame('<input value="milk"><input id="b">'), 'b');"""),
                row(
                    "frameFieldBesideParentText", false,
                    """$milk return inFrame(await frame('<input id="b">'), 'b');""",
                    """put('<input id="a">'); await frame('<input value="milk">'); return focused(byId('a'));""",
                ),
                row(
                    "crossOriginFrame", true,
                    """
                        const f = await frame('<input value="milk">', true);
                        f.focus();
                        return document.activeElement === f && f.contentDocument === null;
                    """.trimIndent(),
                ),
                row("webComponents", true, """component('<input value="milk">'); return inComponent(component('<input id="b">'), 'b');"""),
                row("closedShadowRoot", false, """return inComponent(component('<input id="a" value="milk">', 'closed'), 'a');"""),
                row(
                    "readOnlyFilled", false,
                    """put('<input readonly value="milk"><input id="b">'); return focused(byId('b'));""",
                    """put('<input disabled value="milk"><input id="b">'); return focused(byId('b'));""",
                ),
                row("readOnlyFocused", false, """put('<input id="a" readonly value="https://example.com/s/4f2a">'); byId('a').select(); return focused(byId('a'));"""),
                row("readOnlyFocusedBesideText", true, """$milk put('<input id="b" readonly value="https://example.com/s/4f2a">'); return focused(byId('b'));"""),
                row("hiddenInput", false, """put('<input type="hidden" value="milk"><input id="b">'); return focused(byId('b'));"""),
                row("hiddenStepText", true, """put('<div style="display: none"><input value="milk"></div><input id="b">'); return focused(byId('b'));"""),
                row("pageFilledFocused", true, """put('<input id="a" value="Sam">'); return focused(byId('a'));"""),
                row("pageFocusedBesidePageFilled", true, """put('<input value="Sam"><textarea id="b"></textarea>'); return focused(byId('b'));"""),
                row(
                    "pageFocusedBesideDefaultDate", false,
                    *listOf("date" to "2026-11-28", "time" to "09:30", "datetime-local" to "2026-11-28T09:30", "month" to "2026-11", "week" to "2026-W48")
                        .map { (type, value) -> """put('<input id="d" type="$type" value="$value"><input id="b">'); return byId('d').type === '$type' && focused(byId('b'));""" }.toTypedArray(),
                ),
            )
            for ((name, holds, pages) in rows) {
                for ((index, page) in pages.withIndex()) {
                    assertEquals("$name $index: the page didn't take its focus", "true", took(page))
                    assertEquals("$name $index", holds.toString(), evaluate(view, AppPage.typingScript))
                }
            }
        } finally {
            onMain { view.destroy() }
        }
    }

    /**
     * A page held by a long task that doesn't answer within 2 seconds counts as not typing,
     * so what asks, the last check before a page gives way to its copy among them, doesn't
     * wait on it.
     */
    @Test
    fun testAPageThatDoesntAnswerCountsAsNotTyping() {
        webViewReady()
        val view = onMain {
            WebView(ApplicationProvider.getApplicationContext()).also { view ->
                WebViewSetup.configure(view)
                view.webViewClient = TestWebViewClient()
            }
        }
        try {
            onMain { view.loadDataWithBaseURL("https://example.com/", """<input id="text">""", "text/html", "utf-8", null) }
            waitFor("the page") { evaluate(view, "String(!!document.getElementById('text'))") == "true" }
            evaluate(view, "document.getElementById('text').focus(); 0")
            assertTrue(runBlocking(Dispatchers.Main) { AppPage.isActing(view) })
            onMain { view.evaluateJavascript("{ const end = Date.now() + 6000; while (Date.now() < end); }", null) }
            val start = TimeSource.Monotonic.markNow()
            val held = runBlocking(Dispatchers.Main) { AppPage.isActing(view) }
            val waited = start.elapsedNow()
            assertFalse(held)
            assertTrue("answered after $waited", waited < 4.seconds)
        } finally {
            onMain { view.destroy() }
        }
    }
}

/** An app's page, in a real web view, ends its first load whatever WebView reports about the loads it replaced. */
@RunWith(AndroidJUnit4::class)
class CoordinatorLoadTests {
    private val model get() = OvenlightApp.model
    private var app: WebApp? = null

    @Before
    fun setUp() = webViewReady()

    @After
    fun tearDown() {
        // The registry drops the app's views, which WebView takes only on the main thread.
        app?.let { app -> runBlocking(Dispatchers.Main) { model.registry.remove(app.id) } }
    }

    /**
     * The page of an app with no route to its host, so its gate gives up at once and loads
     * nothing, with its requests answered from [pages]: each path's delay and body.
     */
    private fun open(pages: Map<String, Pair<Long, String>>): AppPage {
        val app = onMain { model.registry.add(URI("https://first-load.example.invalid/")) }.also { app = it }
        val page = onMain { model.pool.page(app) }
        page.testAnswers = { request ->
            pages[request.url.path]?.let { (delay, body) ->
                Thread.sleep(delay)
                WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), body.byteInputStream())
            }
        }
        return page
    }

    private fun loaded(page: AppPage) = runCatching { waitFor("the first load") { page.hasLoadedOnce.value } }.isSuccess

    /** A start page that sends itself on while one of its images still loads: the load that took its place counts. */
    @Test
    fun testAStartPageThatSendsItselfOn() {
        val page = open(
            mapOf(
                "/" to (0L to """<img src="/slow.png"><script>setTimeout(() => location.href = "/next", 50)</script>"""),
                "/slow.png" to (3_000L to ""),
                "/next" to (0L to "<h1>Next</h1>"),
            ),
        )
        onMain { page.loadStart() }
        assertTrue("still loading at ${onMain { page.view.url }}", loaded(page))
        assertEquals("Next", evaluate(page.view, "document.body.innerText"))
    }

    /**
     * Reload, as the gate does once its probe answers, while the first page is still on its
     * way: WebView finishes the load it replaced on its first, empty document, which doesn't
     * count.
     */
    @Test
    fun testReloadBeforeTheFirstPage() {
        val page = open(mapOf("/" to (1_500L to "<h1>Slow</h1>")))
        onMain { page.loadStart() }
        Thread.sleep(700)
        onMain { page.loadStart(reload = true) }
        assertTrue("still loading at ${onMain { page.view.url }}", loaded(page))
        assertEquals("Slow", evaluate(page.view, "document.body.innerText"))
    }
}

/** The phone's copies, as Ovenlight comes and goes. */
@RunWith(AndroidJUnit4::class)
class CopyLifecycleTests {
    /** A copy that grows too old while Ovenlight runs goes the next time it comes to the front, not at the next launch. */
    @Test
    fun testAnAgedCopyGoesWithoutARelaunch() {
        val model = OvenlightApp.model
        val store = CopyStore.shared
        // An app's store, which the sweep of stores no app uses leaves alone.
        val app = onMain { model.registry.add(URI("https://aged-copy.example.invalid/")) }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.moveToState(Lifecycle.State.CREATED)
                saveCopy(recipeBox, store, app.dataStoreID, fetched = Instant.now() - CopyStore.maxAge.toJavaDuration() - java.time.Duration.ofMinutes(1))
                scenario.moveToState(Lifecycle.State.RESUMED)
                waitFor("the copy to go") { !store.directory(app.dataStoreID).exists() }
            }
        } finally {
            runBlocking(Dispatchers.Main) { model.registry.remove(app.id) }
        }
    }
}

/**
 * Android only: the phone's seal, with no key yet, as a copy's first bodies are sealed at once:
 * they share the one key the store makes, and a new key replaces it.
 */
@RunWith(AndroidJUnit4::class)
class KeystoreSealTests {
    @Test
    fun testFirstSealsAtOnceShareOneKey() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        listOf("keep-warm-copies", "keep-warm-copies-unlocked").forEach(keyStore::deleteEntry)
        val seal = KeystoreSeal(context.getSystemService(KeyguardManager::class.java))
        val root = File(context.cacheDir, "copies-${UUID.randomUUID()}")
        try {
            val store = CopyStore(root, seal)
            val id = UUID.randomUUID()
            val answers = (0 until 8).map { Answer("/$it", body = "body $it") }
            val start = CountDownLatch(1)
            val written = arrayOfNulls<Result<Unit>>(answers.size)
            val threads = answers.indices.map { i ->
                kotlin.concurrent.thread { start.await(); written[i] = runCatching { store.writeBody(answers[i].body.toByteArray(), sha(answers[i].body), id) } }
            }
            start.countDown()
            threads.forEach { it.join() }
            written.forEach { it!!.getOrThrow() }
            store.commit(manifest(answers), Instant.now(), id)
            val copy = store.copy(id)!!
            copy.manifest.entries.forEachIndexed { i, entry -> assertEquals("body $i", copy.body(entry)?.decodeToString()) }
            seal.newKey()
            assertNull("sealed under the key replaced", copy.body(copy.manifest.entries[0]))
        } finally {
            root.deleteRecursively()
        }
    }
}
