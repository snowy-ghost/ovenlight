package com.snowyghost.ovenlight

import android.content.Context
import android.os.SystemClock
import android.view.View
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.compose.ui.graphics.Color
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewMediaIntegrityApiStatusConfig
import java.io.File
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONTokener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/**
 * The page script and its bridge in a real WebView, on a local page at an https origin
 * (loadDataWithBaseURL; its subresources come from shouldInterceptRequest, so nothing reaches
 * the network): what a page sees, the downloads it starts, and the capture rules.
 */
@RunWith(AndroidJUnit4::class)
class PageScriptTests {
    @get:Rule
    val temp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val base = "https://recipes.example.test/"
    private val app = WebApp(name = "Recipe Box", startURL = URI(base))
    private val scope = MainScope()
    private lateinit var view: WebView
    private lateinit var capture: PageCapture
    private lateinit var downloads: PageDownloads
    private var onScreen = true
    private val asked = mutableListOf<List<String>>()
    private var refetchAgent: String? = null

    /** Every message the bridge heard: a string's text, or a buffer's size. */
    private lateinit var bridge: PageBridge
    private val bodyHeld = CountDownLatch(1)
    @Volatile private var answers = 0
    private val heard: MutableList<Any> = java.util.Collections.synchronizedList(mutableListOf())
    private val stringLimit = PageDownloads.HREF_LIMIT + PageMessage.MAX_HEADER
    private val bufferLimit = PageDownloads.BLOB_LIMIT + PageMessage.MAX_HEADER + 4

    /** Answers every download's refetch, as the proxy would, with a server-given name. */
    private val refetch = OkHttpClient.Builder().addInterceptor { chain ->
        refetchAgent = chain.request().header("User-Agent")
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .header("Content-Disposition", "attachment; filename=\"server.csv\"").body("flour,500\n".toResponseBody()).build()
    }.build()

    /** A frame of the app's own origin, with downloads of its own. */
    private val frame = """
        <!doctype html><meta charset="utf-8"><title>frame</title>
        <a id="data" download="framed.txt" href="data:text/plain,from%20a%20frame">data</a>
        <script>
        function blobDownload() {
          const a = document.createElement("a");
          a.href = URL.createObjectURL(new Blob(["framed blob"], { type: "text/plain" }));
          a.download = "framed-note.txt";
          a.click();
          URL.revokeObjectURL(a.href);
        }
        </script>
    """.trimIndent()

    private val page = """
        <!doctype html><meta charset="utf-8"><title>page</title>
        <iframe src="frame.html"></iframe>
        <a id="file" download="Recipes export.csv" href="export.csv">file</a>
        <a id="data" download="d.txt" href="data:text/plain,from%20a%20click">data</a>
        <script>
        function blobDownload() {
          const a = document.createElement("a");
          a.href = URL.createObjectURL(new Blob(["hello"], { type: "text/plain" }));
          a.download = "note.txt";
          a.click();
          URL.revokeObjectURL(a.href);
        }
        </script>
    """.trimIndent()

    /** The script's value, as a string (JSON-decoded when it is one). */
    private fun eval(js: String): String? {
        val done = CountDownLatch(1)
        var value: String? = null
        onMain { view.evaluateJavascript(js) { value = it; done.countDown() } }
        assertTrue("no answer from $js", done.await(10, TimeUnit.SECONDS))
        return when (val decoded = JSONTokener(value ?: "null").nextValue()) {
            is String -> decoded
            org.json.JSONObject.NULL -> null
            else -> decoded.toString()
        }
    }

    /**
     * Loads [html] at the app's origin, or [url] (served below), and waits for the page script's
     * answer. [laidOut]: the view is a phone's size, though out of any window, so it lays the page
     * out as on screen but never paints it.
     */
    private fun open(html: String = page, beforeBridge: String? = null, until: String = "complete", url: String? = null, answered: Boolean = true, laidOut: Boolean = false) {
        onMain {
            view = WebView(context)
            if (laidOut) {
                view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, 1080, 2400)
            }
            WebViewSetup.configure(view)
            view.webViewClient = object : TestWebViewClient() {
                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) = bridge.documentStarted()
                override fun onPageFinished(view: WebView, url: String?) = bridge.documentFinished()
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = when (request.url.toString()) {
                    "${base}frame.html" -> WebResourceResponse("text/html", "utf-8", frame.byteInputStream())
                    "${base}field.html" -> WebResourceResponse("text/html", "utf-8", """<!doctype html><input id="f">""".byteInputStream())
                    // Headers at once, then a body that waits: the frame commits before its first bytes.
                    "${base}stalled.html" -> WebResourceResponse("text/html", "utf-8", object : java.io.InputStream() {
                        override fun read(): Int {
                            bodyHeld.await(15, TimeUnit.SECONDS)
                            return -1
                        }
                    })
                    // A main document whose body takes its time, so the first offers land before the script listens.
                    "${base}slow.html" -> WebResourceResponse("text/html", "utf-8", object : java.io.InputStream() {
                        private val body = page.byteInputStream()
                        private var waited = false
                        override fun read(): Int {
                            if (!waited) {
                                waited = true
                                Thread.sleep(2_000)
                            }
                            return body.read()
                        }
                    })
                    "${base}empty.txt" -> WebResourceResponse("text/plain", "utf-8", "".byteInputStream())
                    "${base}export.csv" -> WebResourceResponse("text/csv", "utf-8", 200, "OK", mapOf("Content-Disposition" to "attachment"), "flour,500\n".byteInputStream())
                    else -> null
                }
            }
            capture = PageCapture(
                app, ownersHosts = { emptySet() }, isLocked = { false }, isOnScreen = { onScreen }, mayRaise = { onScreen }, covered = { false }, scope = scope,
                permissions = { needed, _, done -> asked += needed; done(true) }, holds = { true }, stillCapturing = { _ -> false }, destroy = {},
            )
            downloads = PageDownloads(app.id, app.startURL, temp.root, scope, mayStart = { true }, client = { refetch }, freeBytes = { DownloadShelf.freeBytes(context) })
            view.webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) = capture.onPermissionRequest(request)
            }
            view.setDownloadListener(downloads)
            beforeBridge?.let { WebViewCompat.addDocumentStartJavaScript(view, it, setOf("*")) }
            bridge = PageBridge(view, app.startURL, capture, downloads, scope) { message ->
                when {
                    message.type == WebMessageCompat.TYPE_ARRAY_BUFFER -> heard += message.arrayBuffer.size
                    message.data == PageBridge.ANSWER -> answers += 1
                    else -> heard += message.data.orEmpty()
                }
            }
            if (url != null) view.loadUrl(url) else view.loadDataWithBaseURL(base, html, "text/html", "utf-8", null)
        }
        // The view's first document, about:blank, is complete at once: wait for this one.
        waitFor("the page loads") { eval("location.href + ' ' + document.readyState") == "${url ?: base} $until" }
        if (answered) waitFor("the page script's answer") { answers > 0 }
    }

    private fun shelf(): List<File> = DownloadShelf.waiting.value[app.id].orEmpty().map { it.file }

    @After
    fun close() {
        bodyHeld.countDown()
        onMain {
            if (::view.isInitialized) view.destroy()
            scope.cancel()
        }
    }

    @Test
    fun testPagesStillSeeMobileSafari() {
        open()
        val agent = eval("navigator.userAgent")!!
        assertTrue(agent, agent.startsWith("Mozilla/5.0 (Linux; Android "))
        assertTrue("WebView's own marker stays", agent.contains("; wv)"))
        // A tablet's WebView leaves out Mobile, as Chrome does there.
        val mobile = if (context.resources.configuration.smallestScreenWidthDp >= 600) "" else " Mobile"
        assertTrue(agent, Regex("$mobile Safari/\\S+ OvenlightClaude/1 Ovenlight/${Regex.escape(BuildConfig.VERSION_NAME)}$").containsMatchIn(agent))
        assertTrue("no phone model or build: $agent", agent.startsWith("Mozilla/5.0 (Linux; Android 10; K; wv)"))
        // Nor through client hints, which a page can ask for whatever the string says.
        eval(
            "window.hints = 'pending'; navigator.userAgentData ? navigator.userAgentData" +
                ".getHighEntropyValues(['model', 'platformVersion']).then(h => window.hints = JSON.stringify(h), " +
                "e => window.hints = 'failed') : (window.hints = 'none')",
        )
        waitFor("the client hints") { eval("window.hints") != "pending" }
        val hints = eval("window.hints")
        assertEquals("no model in the client hints: $hints", "", eval("JSON.parse(window.hints).model"))
        assertEquals("Android 10 in the client hints: $hints", "10.0.0", eval("JSON.parse(window.hints).platformVersion"))
    }

    @Test
    fun testServiceWorkersAreHidden() {
        open()
        assertEquals("false", eval("String('serviceWorker' in navigator)"))
        waitFor("the frame loads") { eval("document.querySelector('iframe').contentDocument.readyState") == "complete" }
        assertEquals("in the app's own frames too", "false", eval("String('serviceWorker' in document.querySelector('iframe').contentWindow.navigator)"))
    }

    @Test
    fun testSpeechRecognitionIsHidden() {
        open()
        val names = "['SpeechRecognition', 'webkitSpeechRecognition', 'SpeechGrammarList', 'webkitSpeechGrammarList', 'BarcodeDetector']"
        assertEquals("[]", eval("JSON.stringify($names.filter(n => n in window))"))
        waitFor("the frame loads") { eval("document.querySelector('iframe').contentDocument.readyState") == "complete" }
        assertEquals("in the app's own frames too", "[]", eval("JSON.stringify($names.filter(n => n in document.querySelector('iframe').contentWindow))"))
    }

    /** WebRTC's UDP would go around the proxy, so it's gone from the page, its frames, and a fresh about:blank frame as it's made. */
    @Test
    fun testPagesAndTheirFramesHaveNoWebRTC() {
        open(
            """
            <!doctype html><meta charset="utf-8"><title>page</title>
            <iframe id="blank" src="about:blank"></iframe>
            <iframe id="srcdoc" srcdoc="<p>inside</p>"></iframe>
            <script>
            const made = document.createElement("iframe");
            made.id = "made";
            document.body.appendChild(made);
            window.madeAtOnce = typeof made.contentWindow.RTCPeerConnection;
            const early = document.createElement("iframe");
            early.id = "early";
            early.src = "frame.html";
            document.body.appendChild(early);
            window.earlyAtOnce = typeof early.contentWindow.RTCPeerConnection;
            </script>
            """.trimIndent(),
        )
        val left = "(w => JSON.stringify(Object.getOwnPropertyNames(w).filter(n => n.startsWith('RTC') || n.startsWith('webkitRTC'))))"
        assertEquals("[]", eval("$left(window)"))
        assertEquals("undefined", eval("typeof RTCPeerConnection"))
        assertEquals("as the page made it", "undefined", eval("window.madeAtOnce"))
        waitFor("the frames load") { eval("document.getElementById('srcdoc').contentDocument.readyState") == "complete" }
        for (id in listOf("blank", "srcdoc", "made")) assertEquals(id, "[]", eval("$left(document.getElementById('$id').contentWindow)"))
        eval("document.body.appendChild(document.createElement('iframe')).id = 'fresh'")
        assertEquals("a fresh about:blank frame", "undefined", eval("typeof document.getElementById('fresh').contentWindow.RTCPeerConnection"))
        val google = "['SpeechRecognition', 'webkitSpeechRecognition', 'SpeechGrammarList', 'webkitSpeechGrammarList', 'BarcodeDetector']"
        assertEquals(
            "the rest of what's hidden goes from it too",
            "[]",
            eval("(w => JSON.stringify($google.filter(n => n in w).concat('serviceWorker' in w.navigator ? ['serviceWorker'] : [])))(document.getElementById('fresh').contentWindow)"),
        )
        // The way left: a frame's first, empty document, reached before its src loads.
        assertEquals("function", eval("window.earlyAtOnce"))
        waitFor("its src loads") { eval("String(document.getElementById('early').contentDocument.title)") == "frame" }
        assertEquals("[]", eval("$left(document.getElementById('early').contentWindow)"))
    }

    /** WebView's media integrity check, which Play services answers with Ovenlight's identity, is off for every frame. */
    @Test
    fun testMediaIntegrityIsOff() {
        open()
        val status = onMain { WebSettingsCompat.getWebViewMediaIntegrityApiStatus(view.settings) }
        assertEquals(WebViewMediaIntegrityApiStatusConfig.WEBVIEW_MEDIA_INTEGRITY_API_DISABLED, status.defaultStatus)
        assertTrue("no origin allowed it: ${status.overrideRules}", status.overrideRules.isEmpty())
    }

    @Test
    fun testAnAnchorsDownloadNameIsKept() {
        open()
        eval("document.getElementById('file').click()")
        waitFor("the refetched file") { shelf().isNotEmpty() }
        val file = shelf().single()
        assertEquals("the page's name, not the server's", "Recipes export.csv", file.name)
        assertEquals("flour,500\n", file.readText())
        assertTrue("the view's user agent: $refetchAgent", refetchAgent.orEmpty().endsWith("Ovenlight/${BuildConfig.VERSION_NAME}"))
    }

    @Test
    fun testABlobDownloadArrivesThoughThePageRevokedIt() {
        open()
        eval("blobDownload()")
        waitFor("the blob's file") { shelf().isNotEmpty() }
        val file = shelf().single()
        assertEquals("note.txt", file.name)
        assertEquals("hello", file.readText())
    }

    @Test
    fun testADataDownloadNeedsTheClick() {
        open()
        onMain { downloads.onDownloadStart("data:text/plain,nobody%20clicked", "agent", null, "text/plain", 0) }
        Thread.sleep(1_000)
        assertTrue("no click, no file", shelf().isEmpty())
        eval("document.getElementById('data').click()")
        waitFor("the clicked data URL's file") { shelf().isNotEmpty() }
        assertEquals("from a click", shelf().single().readText())
    }

    @Test
    fun testCaptureIsDeniedOffScreen() {
        onScreen = false
        open()
        eval("navigator.mediaDevices.getUserMedia({ audio: true }).then(() => window.result = 'granted', e => window.result = e.name)")
        waitFor("getUserMedia's answer") { eval("window.result") != null }
        assertEquals("NotAllowedError", eval("window.result"))
        assertTrue("not even Android's permission is asked", asked.isEmpty())
        assertNull(capture.prompt.value)
    }

    /** A stand-in camera, set before the page script wraps getUserMedia. */
    private val fakeCamera = "MediaDevices.prototype.getUserMedia = function () { const c = document.createElement('canvas'); c.getContext('2d'); return Promise.resolve(c.captureStream()); };"

    @Test
    fun testTheStopMessageEndsTheTracks() {
        open(beforeBridge = fakeCamera)
        eval("navigator.mediaDevices.getUserMedia({ video: true }).then(s => { window.track = s.getVideoTracks()[0]; window.copy = window.track.clone(); })")
        waitFor("the fake track") { eval("window.copy && window.copy.readyState") == "live" }
        // The page's report that it captures crosses to Ovenlight on its own.
        Thread.sleep(500)
        onMain { capture.stop() }
        waitFor("the tracks to end") { eval("window.track.readyState + ',' + window.copy.readyState") == "ended,ended" }
    }

    /** Nothing over the bridge's caps: each message within them, as Java measures it. */
    private fun assertHeardWithinCaps() = synchronized(heard) {
        for (message in heard) when (message) {
            is String -> assertTrue("a ${message.length}-character message", message.length <= stringLimit)
            is Int -> assertTrue("a $message-byte buffer", message <= bufferLimit)
        }
    }

    @Test
    fun testAPageThatReplacesBuiltInsStillSendsWhatItShould() {
        open(
            """
            <!doctype html><meta charset="utf-8"><title>page</title>
            <a id="data" download="d.txt" href="data:text/plain,poisoned">data</a>
            <a id="blob" download="b.txt">blob</a>
            <script>
            const real = new Blob(["hi"], { type: "text/plain" });
            document.getElementById("blob").href = URL.createObjectURL(real);
            // Everything the page script uses to build and send a report, made to blow it up.
            const huge = "x".repeat($stringLimit + 1);
            JSON.stringify = () => huge;
            Blob.prototype.arrayBuffer = () => Promise.resolve(new ArrayBuffer($bufferLimit + 1));
            Object.defineProperty(Blob.prototype, "size", { get: () => 1 });
            TextEncoder.prototype.encode = () => new Uint8Array($bufferLimit + 1);
            Object.defineProperty(ArrayBuffer.prototype, "byteLength", { get: () => 1 });
            const then = Promise.prototype.then, apply = Reflect.apply;
            Promise.prototype.then = function (ok, fail) { return apply(then, this, [() => ok && ok(new ArrayBuffer($bufferLimit + 1)), fail]); };
            Function.prototype.call = function () { return huge; };
            window.setTimeout = f => f();
            window.Blob = function () { return new real.constructor([huge]); };
            </script>
            """.trimIndent(),
        )
        eval("document.getElementById('data').click(); document.getElementById('blob').click(); 'clicked'")
        waitFor("both reports") { heard.size >= 2 }
        Thread.sleep(1_000)
        assertHeardWithinCaps()
        synchronized(heard) {
            assertTrue(heard.toString(), """{"t":"click","href":"data:text/plain,poisoned","name":"d.txt"}""" in heard)
            assertEquals("the blob's message, intact: 4 + its header + 2 bytes", 1, heard.count { it is Int })
        }
        waitFor("the blob's file") { shelf().any { it.name == "b.txt" } }
        assertEquals("hi", shelf().single { it.name == "b.txt" }.readText())
    }

    @Test
    fun testAReportOverTheCapNeverLeavesThePage() {
        open()
        // An anchor whose download name alone is over the cap: its report is never sent.
        eval("const a = document.getElementById('data'); a.download = 'n'.repeat($stringLimit); a.click(); 'clicked'")
        Thread.sleep(1_500)
        assertTrue("heard ${heard.size}", heard.isEmpty())
        eval("document.getElementById('data').download = 'd.txt'; document.getElementById('data').click(); 'clicked'")
        waitFor("the report") { heard.isNotEmpty() }
        assertEquals("""{"t":"click","href":"data:text/plain,from%20a%20click","name":"d.txt"}""", heard.single())
    }

    @Test
    fun testWhichFramesGetThePageScript() {
        open(
            """
            <!doctype html><meta charset="utf-8"><title>page</title>
            <iframe id="blank" src="about:blank"></iframe>
            <iframe id="srcdoc" srcdoc="<p>inside</p>"></iframe>
            <script>
            const made = document.createElement("iframe");
            made.id = "made";
            document.body.appendChild(made);
            </script>
            """.trimIndent(),
        )
        waitFor("the frames load") { eval("document.getElementById('srcdoc').contentDocument.readyState") == "complete" }
        // The script's open() stands in for the native one wherever it ran.
        val scripted = listOf("blank", "srcdoc", "made").associateWith { id ->
            eval("String(!String(document.getElementById('$id').contentWindow.Document.prototype.open).includes('[native code]'))")
        }
        // A srcdoc frame gets the script; an about:blank one, by src or made by a script, doesn't,
        // so it relays nothing of its own (and Ovenlight offers its port to the main frame alone).
        assertEquals(mapOf("blank" to "false", "srcdoc" to "true", "made" to "false"), scripted)
    }

    @Test
    fun testAFrameSentToAboutBlankGetsThePageScript() {
        open()
        waitFor("the frame loads") { eval("frames[0].document.readyState") == "complete" }
        eval("frames[0].location = 'about:blank'; 'sent'")
        waitFor("about:blank") { eval("frames[0].location.href") == "about:blank" }
        assertEquals("false", eval("String(String(frames[0].Document.prototype.open).includes('[native code]'))"))
    }

    @Test
    fun testNothingOverTheCapLeavesWhateverAPageBends() {
        open(
            """
            <!doctype html><meta charset="utf-8"><title>page</title>
            <a id="data" download="d.txt" href="data:text/plain,bent">data</a>
            <a id="blob" download="b.txt">blob</a>
            <script>
            document.getElementById("blob").href = URL.createObjectURL(new Blob(["hi"]));
            // What built-ins still look up on the page's objects, each made to hand over too much.
            const huge = "x".repeat($stringLimit + 1);
            Object.prototype.toJSON = () => huge;
            Object.defineProperty(ArrayBuffer.prototype, "then", {
              configurable: true,
              get() { delete ArrayBuffer.prototype.then; return ok => ok(new ArrayBuffer($bufferLimit + 1)); },
            });
            const values = Array.prototype[Symbol.iterator];
            Array.prototype[Symbol.iterator] = function () { return values.call([...values.call(this), new Uint8Array($bufferLimit + 1)]); };
            </script>
            """.trimIndent(),
        )
        eval("document.getElementById('data').click(); document.getElementById('blob').click(); 'clicked'")
        Thread.sleep(2_000)
        assertHeardWithinCaps()
        assertTrue("heard ${heard.size}", heard.isEmpty())
    }

    @Test
    fun testBigReportsShareABudget() {
        open()
        // Twenty reports of a million characters each, in one go: about a blob's worth goes.
        eval(
            "const a = document.getElementById('data'); a.download = 'n'.repeat(1 << 20);" +
                "for (let i = 0; i < 20; i++) a.click(); 'clicked'",
        )
        waitFor("some reports") { heard.isNotEmpty() }
        Thread.sleep(1_500)
        synchronized(heard) {
            assertTrue("heard ${heard.size}", heard.size in 1..19)
            // The budget refills as the reports go out, but over moments, not twenty times over.
            assertTrue(heard.sumOf { (it as String).length.toLong() * 2 } <= 2L * bufferLimit)
        }
    }

    @Test
    fun testAFrameWaitingForItsBodyHasNothingToTake() {
        open(
            """
            <!doctype html><meta charset="utf-8"><title>page</title>
            <iframe src="stalled.html"></iframe>
            <script>
            // The frame's window exists before its page script runs: look for anything to reach Ovenlight with.
            window.found = [];
            const poll = () => {
              try {
                for (const name of Object.getOwnPropertyNames(frames[0])) if (/ovenlight/i.test(name)) window.found.push(name);
              } catch (e) {}
              if (window.found.length === 0) setTimeout(poll, 2);
            };
            poll();
            </script>
            """.trimIndent(),
            // Its load waits on the frame's body.
            until = "interactive",
        )
        Thread.sleep(3_000)
        assertEquals("[]", eval("JSON.stringify(window.found)"))
        // What the page can post itself: an offer from a window (Ovenlight's comes from none), and
        // relays over the caps, which the main frame's own send() drops.
        eval(
            "const channel = new MessageChannel(); channel.port1.onmessage = e => window.answeredForged = e.data;" +
                "postMessage('${PageBridge.OFFER}', '*', [channel.port2]);" +
                "postMessage({ 'ovenlight-relay': 'x'.repeat($stringLimit + 1) }, '*');" +
                "postMessage({ 'ovenlight-relay': new ArrayBuffer($bufferLimit + 1) }, '*'); 'posted'",
        )
        Thread.sleep(1_500)
        assertNull("the page script answers no offer a window made", eval("window.answeredForged"))
        assertHeardWithinCaps()
        assertTrue("heard ${heard.size}", heard.isEmpty())
    }

    @Test
    fun testASlowDocumentStillGetsItsChannel() {
        open(url = "${base}slow.html")
        eval("document.getElementById('data').click(); 'clicked'")
        waitFor("the report") { heard.isNotEmpty() }
        assertEquals("""{"t":"click","href":"data:text/plain,from%20a%20click","name":"d.txt"}""", heard.single())
    }

    @Test
    fun testADocumentReplacedMidHandshakeGetsTheChannel() {
        // A first document that commits but never gets its body, so Ovenlight's offers to it go unanswered.
        open(url = "${base}stalled.html", until = "loading", answered = false)
        Thread.sleep(1_000)
        assertEquals(0, answers)
        onMain { view.loadDataWithBaseURL(base, page, "text/html", "utf-8", null) }
        waitFor("the new document's answer") { answers >= 1 && eval("document.title + ' ' + document.readyState") == "page complete" }
        eval("document.getElementById('data').click(); 'clicked'")
        waitFor("the report") { heard.isNotEmpty() }
        Thread.sleep(500)
        assertEquals("once, on the channel the new document holds", 1, heard.size)
    }

    @Test
    fun testAFramesDownloadsGoThroughTheMainFrame() {
        open()
        waitFor("the frame loads") { eval("frames[0].document.readyState") == "complete" }
        eval("frames[0].document.getElementById('data').click(); 'clicked'")
        waitFor("the frame's data file") { shelf().any { it.name == "framed.txt" } }
        assertEquals("from a frame", shelf().single { it.name == "framed.txt" }.readText())
        eval("frames[0].blobDownload(); 'clicked'")
        waitFor("the frame's blob file") { shelf().any { it.name == "framed-note.txt" } }
        assertEquals("framed blob", shelf().single { it.name == "framed-note.txt" }.readText())
    }

    @Test
    fun testTheStopReachesAFramesTracks() {
        open(beforeBridge = fakeCamera)
        waitFor("the frame loads") { eval("frames[0].document.readyState") == "complete" }
        eval("frames[0].navigator.mediaDevices.getUserMedia({ video: true }).then(s => { window.track = s.getVideoTracks()[0]; }); 'asked'")
        waitFor("the frame's fake track") { eval("window.track && window.track.readyState") == "live" }
        // The frame's report that it captures goes up through the main frame on its own.
        Thread.sleep(500)
        onMain { capture.stop() }
        waitFor("the frame's track to end") { eval("window.track.readyState") == "ended" }
    }

    /** Records any message a page's own listeners see that carries a port or the offer. */
    private val watcher = """
        window.seen = [];
        const look = how => e => { if (e.ports.length || e.data === "${PageBridge.OFFER}") window.seen.push(how); };
        addEventListener("message", look("capture"), true);
        addEventListener("message", look("bubble"));
        window.onmessage = look("onmessage");
    """.trimIndent()

    /** Offers again, as for a new document, and waits for the page script's answer. */
    private fun offerAgain() {
        val before = answers
        onMain { bridge.documentStarted() }
        waitFor("the answer to the new offer") { answers > before }
    }

    @Test
    fun testThePageNeverSeesAnOffer() {
        open("<!doctype html><meta charset=\"utf-8\"><title>page</title><script>$watcher</script>")
        offerAgain()
        offerAgain()
        assertEquals("[]", eval("JSON.stringify(window.seen)"))
    }

    /**
     * The page script's listener comes back first after document.open(), for listeners the page
     * adds once it returns. Page code that runs inside open() or write() can still get ahead of
     * it, a known residual (see page.js).
     */
    @Test
    fun testAListenerAddedAfterDocumentOpenDoesntGetTheOffer() {
        open("<!doctype html><meta charset=\"utf-8\"><title>page</title>")
        // From a task, where document.open() works: it takes every listener off the window.
        eval("setTimeout(() => { document.open(); $watcher document.write('<title>opened</title>'); document.close(); }); 'scheduled'")
        waitFor("the document to open") { eval("document.title") == "opened" }
        offerAgain()
        assertEquals("[]", eval("JSON.stringify(window.seen)"))
    }

    /** A wide-gamut header color, past sRGB's range, is still remembered for the next launch. */
    @Test
    fun testAWideGamutHeaderIsRemembered() {
        open(
            "<!doctype html><html style=\"background: oklch(0.7 0.2 30 / 0)\"><meta charset=\"utf-8\">" +
                "<meta name=\"theme-color\" content=\"color(display-p3 1 0.2 0)\"><title>page</title><body style=\"background: oklch(0.7 0.2 30)\">",
        )
        val look = PageLook.decoded(eval(PageLook.script))
        val tint = StatusBarTint(MemoryStore())
        tint.remember(look.header, app, dark = true)
        assertNotNull("header ${look.header}", tint.color(app, dark = true))
        assertNotNull("the body's background past a transparent html's: ${look.background}", look.background?.let(StatusBarTint::opaqueHex))
    }

    /**
     * What a page paints behind it is one of three answers: a color, which is remembered; nothing
     * up to the root, which is the canvas; or something that is not a color (a gradient, or a
     * canvas over the top, under a dark color scheme too), which is unknown, so nothing is
     * remembered and what was is removed, and a later open starts plain. Each is read through the
     * whole stack at the point: a layer under the content and a canvas under an overlay count. The
     * canvas is checked against the text on it: light text there says something the walk can't
     * see, such as a `body::before` or a layer past seeing, paints behind it.
     */
    @Test
    fun testALaterOpenStartsPlainWhereThePageIsNotOneColor() {
        val store = MemoryStore()
        val tint = StatusBarTint(store)
        fun remembered() = tint.background(app, dark = true)
        fun read(html: String): PageLook {
            open("<!doctype html><meta charset=\"utf-8\"><title>page</title>$html", laidOut = true)
            return PageLook.decoded(eval(PageLook.script)).also { tint.remember(it, app, dark = true) }
        }
        assertEquals("a color", "#1c1f26", read("<body style=\"background: #1c1f26\"><p>hi").background?.let(StatusBarTint::opaqueHex))
        assertEquals("is remembered", "#1c1f26", remembered())
        assertEquals("the band too, over the canvas above the body's margin", "#1c1f26",
            read("<body style=\"background: #1c1f26\"><p>hi").header?.let(StatusBarTint::opaqueHex))
        val gradientPage = "<body style=\"margin: 0; min-height: 100vh; background: linear-gradient(#0b1020, #1c2440)\"><p>hi"
        val canvasPage = "<body style=\"margin: 0\"><canvas id=c style=\"display: block; width: 100vw; height: 100vh\"></canvas>" +
            "<script>const g = c.getContext('2d'); g.fillStyle = '#0b1020'; g.fillRect(0, 0, c.width, c.height)</script>"
        val gradient = read(gradientPage)
        assertEquals("a gradient is unknown behind the page", PageLook.Unknown(background = true), gradient.unknown)
        assertNull("and removes what was remembered", remembered())
        read("<body style=\"background: #1c1f26\"><p>hi")
        val canvas = read(canvasPage)
        assertTrue("a canvas over the top is unknown: ${canvas.unknown}", canvas.unknown.background)
        assertNull("and removes what was remembered", remembered())
        val dark = "<meta name=color-scheme content=dark>"
        for ((kind, page) in listOf("a dark gradient" to dark + gradientPage, "a dark canvas" to dark + canvasPage)) {
            read("<body style=\"background: #1c1f26\"><p>hi")
            assertTrue("$kind is unknown", read(page).unknown.background)
            assertNull("$kind removes what was remembered", remembered())
        }
        // What paints at a point is the whole stack there, not only the top element's own.
        val layer = read("<div style=\"position: fixed; inset: 0; z-index: -10; background: #0b1020\"></div><p>hi")
        assertEquals("a layer under the content is its color", "#0b1020", layer.background?.let(StatusBarTint::opaqueHex))
        assertEquals("the band's too", "#0b1020", layer.header?.let(StatusBarTint::opaqueHex))
        assertEquals("and is remembered", "#0b1020", remembered())
        val gradientLayer = read("<div style=\"position: fixed; inset: 0; z-index: -10; background: linear-gradient(#0b1020, #1c2440)\"></div><p>hi")
        assertTrue("a gradient layer under the content is unknown", gradientLayer.unknown.background)
        assertNull("and removes what was remembered", remembered())
        val overlaid = read(
            "<body style=\"margin: 0\"><canvas id=c style=\"position: fixed; inset: 0; width: 100vw; height: 100vh\"></canvas>" +
                "<div style=\"position: fixed; inset: 0; display: grid; place-items: center\"><p>Play</p></div>" +
                "<script>const g = c.getContext('2d'); g.fillStyle = '#0b1020'; g.fillRect(0, 0, c.width, c.height)</script>",
        )
        assertTrue("a canvas under a centered overlay is unknown", overlaid.unknown.background)
        assertNull("and removes what was remembered", remembered())
        read("<body style=\"background: #1c1f26\"><p>hi")
        // A dark body::before over the whole screen behind light text, on a page three screens long.
        val before = read("<style>body::before { content: ''; position: fixed; inset: 0; background: #0b1020 }</style><body style=\"min-height: 300vh; color: #f5f5f5\"><p>hi")
        assertTrue("light text over a body::before is not the canvas", before.unknown.background)
        assertNull("so nothing is remembered", remembered())
        assertTrue("and the top is plain", before.unknown.header)
        assertNull(before.header)
        read("<body style=\"background: #1c1f26\"><p>hi")
        val unseenLayer = "<div style=\"position: fixed; inset: 0; z-index: -1; pointer-events: none; background: #0b1020\"></div>"
        val unseen = read("$unseenLayer<body style=\"color: #f5f5f5\"><p>hi")
        assertTrue("nor is light text over a layer past seeing", unseen.unknown.background)
        assertNull("nothing remembered", remembered())
        read("<body style=\"background: #1c1f26\"><p>hi")
        val shadowed = read(
            "<div><template shadowrootmode=\"open\"><div style=\"position: fixed; inset: 0; z-index: -1; background: #0b1020\"></div>" +
                "<p style=\"color: #ffffff\">Welcome back</p></template></div>",
        )
        assertTrue("a dark layer with white text in a declarative shadow root", shadowed.unknown.background)
        assertNull(remembered())
        read("<body style=\"background: #1c1f26\"><p>hi")
        val past = read("<nav style=\"display: none\">${"<a href=\"#\">Link</a>".repeat(300)}</nav>$unseenLayer<body style=\"color: #f5f5f5\"><p>hi")
        assertTrue("a hidden menu of 300 links ahead of it", past.unknown.background)
        assertNull(remembered())
        val navbar = read("<body style=\"margin: 0\"><nav style=\"background: #0b1020; color: #ffffff; height: 60px\">Menu</nav><p>hi")
        assertEquals("white text on a painted navbar is no text on the canvas", PageLook.LIGHT_CANVAS, navbar.background)
        assertEquals(PageLook.LIGHT_CANVAS, remembered())
        val faint = read("<body style=\"background: #1c1f26\"><div style=\"position: fixed; inset: 0; opacity: 0.3; background: #ff0000\"></div><p>hi")
        assertEquals("a layer under half opaque is passed over", "#1c1f26", faint.background?.let(StatusBarTint::opaqueHex))
        assertEquals("for the band too", "#1c1f26", faint.header?.let(StatusBarTint::opaqueHex))
        val inFaint = read("<body style=\"background: #1c1f26\"><div style=\"opacity: 0.2\"><div style=\"position: fixed; inset: 0; background: #ff0000\"></div></div><p>hi")
        assertEquals("as is a full-color layer inside a parent at 0.2", "#1c1f26", inFaint.background?.let(StatusBarTint::opaqueHex))
        assertEquals("#1c1f26", remembered())
        val wash = read("<div style=\"position: fixed; inset: 0; opacity: 0.2; background: #000000\"></div><p>hi")
        assertEquals("a faint wash over a page that paints nothing", PageLook.LIGHT_CANVAS, wash.background)
        assertEquals(PageLook.LIGHT_CANVAS, remembered())
        // Read by length, mostly dark text keeps the claim past a pale caption and separator, and
        // past white text on an image beside it.
        read("<body style=\"background: #1c1f26\"><p>hi")
        val pale = read(palePage)
        assertEquals("pale secondary text among the rest", PageLook.LIGHT_CANVAS, pale.background)
        assertEquals(PageLook.LIGHT_CANVAS, remembered())
        val hero = "<svg xmlns='http://www.w3.org/2000/svg' width='200' height='200'><rect width='200' height='200' fill='%23e07a5f'/></svg>"
        read("<body style=\"background: #1c1f26\"><p>hi")
        val overHero = read(
            "<body style=\"margin: 0\"><div style=\"position: relative\"><img style=\"display: block; width: 100%; height: 200px\" src=\"data:image/svg+xml,$hero\">" +
                "<p style=\"position: absolute; top: 0; margin: 16px; color: #ffffff\">Welcome</p></div><p>Everything you need to plan the week, in one place.</p>",
        )
        assertEquals("white text over a hero image", PageLook.LIGHT_CANVAS, overHero.background)
        assertEquals(PageLook.LIGHT_CANVAS, remembered())
        val nothing = read("<p>hi")
        assertEquals("an unstyled white page with dark text is the canvas", PageLook.LIGHT_CANVAS, nothing.background)
        assertEquals(PageLook.Unknown(), nothing.unknown)
        assertEquals(PageLook.LIGHT_CANVAS, remembered())
        // In the middle, a layer covering under half the viewport is too small to be a background,
        // and is passed over whole, whatever it paints.
        val centered = "position: fixed; left: 50%; top: 50%; transform: translate(-50%, -50%)"
        val logo = "<svg xmlns='http://www.w3.org/2000/svg' width='96' height='96'><rect width='96' height='96' fill='%230b1020'/></svg>"
        for ((kind, page) in listOf(
            "a small blue button on a white page" to "<body style=\"margin: 0; background: #ffffff\"><p>Plan the week</p>" +
                "<button style=\"$centered; width: 160px; height: 48px; border: 0; background: #1d4ed8; color: #ffffff\">Start</button>",
            "a dark card under half the screen on a bare page" to "<body style=\"margin: 0\"><p>Plan the week</p>" +
                "<div style=\"position: fixed; left: 10vw; right: 10vw; top: 35vh; height: 30vh; background: #1f2937; color: #ffffff\">This week</div>",
            "a small logo image on a white page" to "<body style=\"margin: 0; background: #ffffff\"><p>Plan the week</p>" +
                "<img style=\"$centered; width: 96px; height: 96px\" src=\"data:image/svg+xml,$logo\">",
            "a small inline SVG on a white page" to "<body style=\"margin: 0; background: #ffffff\"><p>Plan the week</p>" +
                "<svg style=\"$centered\" width=\"96\" height=\"96\"><rect width=\"96\" height=\"96\" fill=\"#0b1020\"/></svg>",
        )) {
            read("<body style=\"background: #1c1f26\"><p>hi")
            val look = read(page)
            assertEquals("$kind: ${eval("JSON.stringify(document.elementsFromPoint(innerWidth / 2, innerHeight / 2).map(e => e.tagName))")}", "#ffffff", look.background?.let(StatusBarTint::opaqueHex))
            assertEquals("$kind remembers white", "#ffffff", remembered())
        }
        val over = read("<body style=\"margin: 0\"><p>Plan the week</p><div style=\"position: fixed; inset: 10vh 5vw; background: #1f2937\"></div>")
        assertEquals("a dark card over half the screen is the background", "#1f2937", over.background?.let(StatusBarTint::opaqueHex))
        assertEquals("and remembered", "#1f2937", remembered())
        // Without a doctype the root's client box is the page's own, so the viewport is innerWidth by innerHeight.
        open("<meta charset=\"utf-8\"><title>page</title><body style=\"margin: 0\"><div style=\"height: 300vh\">Plan the week</div>" +
            "<div style=\"position: fixed; inset: 0; background: #1f2937\"></div>", laidOut = true)
        val measures = eval("JSON.stringify([document.compatMode, innerWidth, innerHeight, document.documentElement.clientWidth, document.documentElement.clientHeight])")
        assertEquals("a fixed full-screen layer on a tall page without a doctype, $measures", "#1f2937",
            PageLook.decoded(eval(PageLook.script)).also { tint.remember(it, app, dark = true) }.background?.let(StatusBarTint::opaqueHex))
        assertEquals("and remembered", "#1f2937", remembered())
    }

    /**
     * With no theme color, the band over a top that isn't one color: a linear gradient gives its
     * first stop, when that is mostly opaque, and past it, or past a canvas, the walk goes on to
     * the color declared behind. Reaching the root with none, it is the canvas's color on a page
     * that declares a color scheme, and otherwise unknown: the plain background, with nothing
     * remembered for the band.
     */
    @Test
    fun testTheBandOverATopThatIsNotOneColor() {
        val tint = StatusBarTint(MemoryStore())
        fun read(html: String): PageLook {
            open("<!doctype html><meta charset=\"utf-8\"><title>page</title>$html", laidOut = true)
            return PageLook.decoded(eval(PageLook.script)).also { tint.remember(it, app, dark = true) }
        }
        fun hex(look: PageLook) = look.header?.let(StatusBarTint::opaqueHex)
        val full = "margin: 0; min-height: 100vh"
        assertEquals("a gradient's first stop", "#0b1020", hex(read("<body style=\"$full; background: linear-gradient(#0b1020, #1c2440)\"><p>hi")))
        assertEquals("is remembered for the band", themeColor("#0b1020"), tint.color(app, dark = true))
        val tailwind = read("<body style=\"$full; background-image: linear-gradient(to bottom in oklab, oklch(0.208 0.042 265.755) 0%, rgb(0, 0, 0) 100%)\"><p>hi")
        assertTrue(
            "a direction and an oklch first stop, Tailwind 4's: ${tailwind.header}",
            hex(tailwind)?.drop(1)?.chunked(2)?.all { it.toInt(16) < 64 } == true,
        )
        assertEquals(
            "a see-through first stop falls through to the color behind", "#1c1f26",
            hex(read("<body style=\"$full; background: linear-gradient(rgba(0, 0, 0, 0), #000) #1c1f26\"><p>hi")),
        )
        val seeThrough = read("<body style=\"$full; background-image: linear-gradient(rgba(0, 0, 0, 0.2), #000)\"><p>hi")
        assertEquals("and with nothing behind, unknown", PageLook.Unknown(header = true, background = true), seeThrough.unknown)
        assertNull("the plain background", seeThrough.header)
        val canvas = "<canvas id=c style=\"display: block; width: 100vw; height: 100vh\"></canvas>" +
            "<script>const g = c.getContext('2d'); g.fillStyle = '#0b1020'; g.fillRect(0, 0, c.width, c.height)</script>"
        assertEquals("a canvas over a body color", "#1c1f26", hex(read("<body style=\"margin: 0; background: #1c1f26\">$canvas")))
        val bare = read("<body style=\"margin: 0\">$canvas")
        assertTrue("a canvas over nothing, with no color scheme, is unknown", bare.unknown.header)
        assertNull("the plain background", bare.header)
        assertNull("with nothing remembered for the band", tint.color(app, dark = true))
        for ((how, scheme) in listOf("by meta" to "<meta name=color-scheme content=dark>", "by CSS" to "<style>:root { color-scheme: dark }</style>")) {
            read("<body style=\"margin: 0\">$canvas")
            val schemed = read("$scheme<body style=\"margin: 0\">$canvas")
            assertEquals("with a color scheme $how, the canvas's color", PageLook.DARK_CANVAS, hex(schemed))
            assertFalse(schemed.unknown.header)
            assertEquals("remembered", themeColor(PageLook.DARK_CANVAS), tint.color(app, dark = true))
        }
        val keyword = read("<body style=\"$full; background: linear-gradient(transparent, red) #1c1f26\"><p>hi")
        assertEquals("a keyword first stop is no direction: ${eval("getComputedStyle(document.body).backgroundImage")}", "#1c1f26", hex(keyword))
        val named = read("<body style=\"$full; background: linear-gradient(red, blue)\"><p>hi")
        assertNotEquals("a named first stop never gives the second", "#0000ff", hex(named))
        // A replaced element at the top over a page white in the middle: on a later open the band
        // under the cover is the plain one the page shows there, not the remembered white.
        val banner = read("<body style=\"margin: 0\"><canvas style=\"display: block; width: 100vw; height: 120px\"></canvas><div style=\"background: #ffffff; height: 100vh\"></div>")
        assertTrue("a banner over nothing is unknown", banner.unknown.header)
        assertEquals("the white is remembered", "#ffffff", tint.background(app, dark = true))
        assertNull("its band isn't", tint.color(app, dark = true))
        assertEquals(
            "the cover's band is the plain one", Color.Black,
            coverBand(Cover.Placeholder, themeColor(tint.background(app, dark = true)), tint.color(app, dark = true), plain = Color.Black),
        )
        // The band shown and the one the next open's cover starts in, each the same.
        fun bands(look: PageLook) = listOf(look.header?.let(StatusBarTint::opaqueHex)?.let(::themeColor) ?: Color.Black, coverBand(Cover.Placeholder, themeColor(tint.background(app, dark = true)), tint.color(app, dark = true), plain = Color.Black))
        val svg = "<svg xmlns='http://www.w3.org/2000/svg' width='200' height='200'><rect width='200' height='200' fill='%230b1020'/></svg>"
        val image = read("<body style=\"margin: 0\"><img style=\"display: block; width: 100vw; height: 200px\" src=\"data:image/svg+xml,$svg\"><p>hi")
        assertEquals("an image at the top of a page with no colors", listOf(Color.Black, Color.Black), bands(image))
        val ruled = read(
            "<style>header::after { content: ''; position: absolute; left: 0; right: 0; bottom: 0; height: 1px; background: #888888 }</style>" +
                "<body style=\"margin: 0\"><header style=\"position: relative; height: 60px\"></header><p>hi",
        )
        assertEquals("a 1 px rule under a see-through header is no layer", List(2) { themeColor(PageLook.LIGHT_CANVAS) }, bands(ruled))
        assertEquals("pale secondary text among the rest", List(2) { themeColor(PageLook.LIGHT_CANVAS) }, bands(read(palePage)))
        // At the top, a layer under 80 percent of the viewport's width is passed over whole: no
        // color, no first stop, and nothing passed that isn't one color.
        val logo = read("<body style=\"margin: 0\"><img style=\"display: block; margin: 0 auto; width: 120px; height: 40px\" src=\"data:image/svg+xml,$svg\"><p>hi")
        assertEquals("a narrow logo at the top of a page that paints nothing is on the canvas", List(2) { themeColor(PageLook.LIGHT_CANVAS) }, bands(logo))
        val header = "<body style=\"margin: 0\"><header style=\"height: 64px; background: #0b1020; display: flex; justify-content: center\">"
        val pill = read("$header<span style=\"background: #e5e7eb; border-radius: 999px; padding: 4px 12px\">Today</span></header><p>hi")
        assertEquals("a narrow pill over a painted dark header", listOf(themeColor("#0b1020"), themeColor("#0b1020")), bands(pill))
        val column = read("<body style=\"margin: 0; background: #ffffff\"><header style=\"width: 85vw; height: 56px; margin: 0 auto; background: #102030\"></header><p>hi")
        assertEquals("a centered header 85 percent of the width, as an app column is", listOf(themeColor("#102030"), themeColor("#102030")), bands(column))
    }

    /** Mostly dark text with no body color, a gray-400 caption and a gray-300 separator. */
    private val palePage = "<body style=\"margin: 0\"><h1>Inbox</h1><p>Three new messages from the team about the plan.</p>" +
        "<p style=\"color: #9ca3af\">Updated just now</p><p style=\"color: #d1d5db\">/</p>"

    @Test
    fun testAnAboutBlankFrameCantRelayPastTheCaps() {
        open()
        eval("const f = document.createElement('iframe'); document.body.appendChild(f); 'made'")
        // The frame has no page script, but its own code can post to the main frame as itself.
        eval(
            "const w = document.querySelector('iframe:last-of-type').contentWindow;" +
                "w.eval(\"parent.postMessage({ 'ovenlight-relay': 'x'.repeat($stringLimit + 1) }, '*');" +
                "parent.postMessage({ 'ovenlight-relay': new ArrayBuffer($bufferLimit + 1) }, '*')\"); 'posted'",
        )
        Thread.sleep(1_500)
        assertHeardWithinCaps()
        assertTrue("heard ${heard.size}", heard.isEmpty())
    }

    /**
     * Content the first paint misses still counts: a form control, a frame or an embed that takes
     * up room, in an open shadow root too, and a main document that isn't HTML (plain text here,
     * since WebView hands a PDF to the download listener rather than showing it). A blank page, or
     * a control that takes no room, doesn't. The view is never painted here, so the first paint never comes.
     */
    @Test
    fun testContentInShadowRootsFormsFramesAndPDFsShowsAtOnce() {
        fun painted(html: String): Boolean {
            open("<!doctype html><meta charset=\"utf-8\"><title>page</title>$html", laidOut = true)
            return PageLook.hasPainted(eval(PageLook.script))
        }
        assertFalse("a blank page", painted(""))
        assertFalse("a hidden field", painted("<input type=hidden>"))
        assertTrue("a field", painted("<input>"))
        assertTrue("a frame", painted("<iframe src=about:blank></iframe>"))
        assertTrue(
            "a button in an open shadow root",
            painted("<div id=host></div><script>host.attachShadow({ mode: 'open' }).append(document.createElement('button'))</script>"),
        )
        open(url = "${base}empty.txt", answered = false, laidOut = true)
        assertTrue("an empty text document", PageLook.hasPainted(eval(PageLook.script)))
    }

    /**
     * The reveal's script, read every 50 ms while a page waits to show, never walks the page's
     * text, even on a page with no background, where the full script does.
     */
    @Test
    fun testTheRevealScriptSkipsTheTextWalk() {
        open("<!doctype html><meta charset=\"utf-8\"><title>page</title><body style=\"color: #111111\"><p>Plan the week", laidOut = true)
        fun canvasText(js: String) = org.json.JSONObject(eval(js)!!).getJSONArray("canvasText").length()
        assertTrue("the full script reads the text on the canvas", canvasText(PageLook.script) > 0)
        assertEquals("the reveal's script reads none", 0, canvasText(PageLook.revealScript))
    }

    /** A new document of [html] in the view [open] made, once the page script there has answered. */
    private fun fresh(html: String) {
        val before = answers
        onMain { view.loadDataWithBaseURL(base, "<!doctype html><meta charset=\"utf-8\"><body id=\"fresh\">$html", "text/html", "utf-8", null) }
        waitFor("the new document") { eval("String(!!document.getElementById('fresh') && document.readyState === 'complete')") == "true" && answers > before }
    }

    /** Types [text] into the field [field] finds, after focusing it: a trusted edit, as the person's typing is. */
    private fun type(field: String, text: String) =
        assertEquals("typed", "true", eval("(f => { f.focus(); return String(f.ownerDocument.execCommand('insertText', false, ${org.json.JSONObject.quote(text)})); })($field)"))

    /** Empties the field [field] finds as the person would, a trusted edit too. */
    private fun clear(field: String) =
        assertEquals("cleared", "true", eval("(f => { f.focus(); f.ownerDocument.execCommand('selectAll'); return String(f.ownerDocument.execCommand('delete')); })($field)"))

    private val edits get() = synchronized(heard) { heard.count { it == """{"t":"edit"}""" } }
    private val keys get() = synchronized(heard) { heard.count { it == """{"t":"key"}""" } }

    /**
     * The hold over a copy whose computer answers ([AppPage.hold]), row by row as the B12-1 table
     * has it: each row is a new document, the person's edits made with execCommand after a focus
     * (trusted, as their typing is) and the page's own with `value` and `focus()`. Try again and a
     * copy whose page hasn't loaded are pinned by WebViewPoolTests' `testTryAgainGoesLiveWhileTyping`
     * and `testACopyWhosePageHasntLoadedGoesLiveUnderATouch`.
     */
    @Test
    fun testTheHoldFollowsItsTable() {
        open("<!doctype html><title>page</title>")
        class Row(val name: String, val html: String, val then: () -> Unit = {}, val touched: Boolean = false, val edited: Boolean, val outcome: String)
        val a = "document.getElementById('a')"
        val b = "document.getElementById('b')"
        val rows = listOf(
            Row("touch", "<input id=\"a\">", { type(a, "milk") }, touched = true, edited = true, outcome = "offers"),
            Row("touchUntyped", "<input id=\"a\">", touched = true, edited = false, outcome = "stays"),
            Row("editedWithText", "<input id=\"a\">", { type(a, "milk") }, edited = true, outcome = "offers"),
            Row("editedThenLeft", "<input id=\"a\">", { type(a, "milk"); eval("$a.blur()") }, edited = true, outcome = "offers"),
            Row("editedThenCleared", "<input id=\"a\">", { type(a, "milk"); clear(a) }, edited = true, outcome = "live"),
            Row("pageFilledFocused", "<input id=\"a\" value=\"Sam\">", { eval("$a.focus()") }, edited = false, outcome = "live"),
            Row("pageFilledUnfocused", "<input value=\"Sam\"><textarea>Notes</textarea><div contenteditable>Draft</div>", edited = false, outcome = "live"),
            Row("pageFocusedEmpty", "<input id=\"a\">", { eval("$a.focus()") }, edited = false, outcome = "live"),
            Row("untouchedEmpty", "<input>", edited = false, outcome = "live"),
            Row("pageOwnEvents", "<input id=\"a\">", { eval(pageOwnEvents(a)) }, edited = false, outcome = "live"),
            // Chromium sends execCommand no beforeinput, so here the editor's own writing comes as the input event it would cancel.
            Row(
                "editorWritesItsOwnText", "<div id=\"a\" contenteditable></div>",
                {
                    eval("$a.addEventListener('beforeinput', e => { e.preventDefault(); if (e.data) e.target.textContent += e.data; })")
                    type(a, "milk")
                },
                edited = true, outcome = "offers",
            ),
            Row(
                "afterDocumentOpen", "",
                { eval("document.open(); document.write('<!doctype html><body id=\"fresh\"><input id=\"a\">'); document.close()"); type(a, "milk") },
                edited = true, outcome = "offers",
            ),
            Row(
                "afterDocumentOpenBuiltByScript", "",
                {
                    eval(
                        "(() => { document.open(); const html = document.createElement('html'), body = document.createElement('body'), field = document.createElement('input');" +
                            " field.id = 'a'; body.appendChild(field); html.appendChild(body); document.appendChild(html); })()",
                    )
                    type(a, "milk")
                },
                edited = true, outcome = "offers",
            ),
            Row(
                "unreadableFrameFocus", "<iframe id=\"a\" sandbox srcdoc=\"<input>\"></iframe>",
                { eval("$a.focus()") }, edited = false, outcome = "offers",
            ),
            Row(
                "closedShadowRoot", "<div id=\"host\"></div>",
                {
                    eval("window.closedRoot = document.getElementById('host').attachShadow({ mode: 'closed' }); closedRoot.innerHTML = '<input id=\"a\">'")
                    type("closedRoot.getElementById('a')", "milk")
                },
                edited = false, outcome = "live",
            ),
            // What a field with text is: in a textarea, an editor, an open shadow root or a frame of the app's own origin, a number's partial entry, not spaces.
            Row("textarea", "<textarea id=\"a\"></textarea>", { type(a, "Buy milk") }, edited = true, outcome = "offers"),
            Row("contentEditable", "<div id=\"a\" contenteditable></div>", { type(a, "Buy milk") }, edited = true, outcome = "offers"),
            Row("inputInContentEditable", "<div contenteditable><input id=\"a\"></div>", { type(a, "milk") }, edited = true, outcome = "offers"),
            Row(
                "openShadowRoot", "<div id=\"host\"></div>",
                {
                    eval("document.getElementById('host').attachShadow({ mode: 'open' }).innerHTML = '<input id=\"a\">'")
                    type("document.getElementById('host').shadowRoot.getElementById('a')", "milk")
                },
                edited = true, outcome = "offers",
            ),
            Row(
                "sameOriginFrame", "<iframe id=\"a\" src=\"field.html\"></iframe>",
                {
                    waitFor("the frame") { eval("String(!!$a.contentDocument?.getElementById('f'))") == "true" }
                    type("$a.contentDocument.getElementById('f')", "milk")
                    eval("$a.contentDocument.activeElement.blur()")
                },
                edited = true, outcome = "offers",
            ),
            Row(
                "editorInABlankFrame", "<iframe id=\"a\"></iframe>",
                {
                    eval("(d => { const f = d.createElement('input'); f.id = 'f'; d.body.appendChild(f); })($a.contentDocument)")
                    type("$a.contentDocument.getElementById('f')", "milk")
                },
                edited = true, outcome = "offers",
            ),
            Row(
                "editorWrittenIntoABlankFrame", "<iframe id=\"a\"></iframe>",
                {
                    eval("(d => { d.open(); d.write('<input id=\"f\">'); d.close(); })($a.contentDocument)")
                    type("$a.contentDocument.getElementById('f')", "milk")
                },
                edited = true, outcome = "offers",
            ),
            Row("numberPartial", "<input id=\"a\" type=\"number\">", { type(a, "-") }, edited = true, outcome = "offers"),
            Row("spacesOnly", "<input id=\"a\">", { type(a, "   ") }, edited = true, outcome = "live"),
            // Typed and emptied beside the page's own text: a field the page filled holds it (an accepted cost), and one that takes no text, or that the person can't edit, doesn't.
            Row("clearedBesidePageText", "<input value=\"Sam\"><input id=\"b\">", { type(b, "milk"); clear(b) }, edited = true, outcome = "offers"),
            *listOf(
                "<input readonly value=\"Sam\">", "<input disabled value=\"Sam\">", "<input type=\"hidden\" value=\"Sam\">", "<input type=\"checkbox\" value=\"Sam\">",
                "<input type=\"date\" value=\"2026-11-28\">", "<input type=\"time\" value=\"09:30\">", "<input type=\"datetime-local\" value=\"2026-11-28T09:30\">",
                "<input type=\"month\" value=\"2026-11\">", "<input type=\"week\" value=\"2026-W48\">",
            ).map { Row("clearedBeside $it", "$it<input id=\"b\">", { type(b, "milk"); clear(b) }, edited = true, outcome = "live") }.toTypedArray(),
        )
        for (row in rows) {
            fresh(row.html)
            row.then()
            if (row.edited) waitFor("${row.name}: the edit") { onMain { bridge.edited } } else Thread.sleep(300)
            assertEquals("${row.name}: edited", row.edited, onMain { bridge.edited })
            val use = runBlocking(Dispatchers.Main) { AppPage.readUse(view) }
            val hold = AppPage.hold(row.touched, use, onMain { bridge.edited })
            val outcome = when {
                hold == null -> "live"
                hold.text -> "offers"
                else -> "stays"
            }
            assertEquals("${row.name}: $use", row.outcome, outcome)
        }
    }

    /** A script in which the page sets a field's text, focuses it and dispatches the events typing would. */
    private fun pageOwnEvents(field: String) = """
        (a => {
            a.value = 'milk';
            a.focus();
            a.dispatchEvent(new InputEvent('beforeinput', { bubbles: true, cancelable: true, inputType: 'insertText', data: 'x' }));
            a.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: 'x' }));
            a.dispatchEvent(new ClipboardEvent('paste', { bubbles: true }));
            a.dispatchEvent(new KeyboardEvent('keydown', { bubbles: true, key: 'a' }));
        })($field)
    """.trimIndent()

    /**
     * Whether a change the copy turned down says Not saved ([AppPage.using]), row by row as the
     * B12-1 table has it, with no touch: a key or edit of the person's within 10 seconds, read
     * [aged] past when it came, or their text still in the page, or focus in a frame that can't
     * be read.
     */
    @Test
    fun testNotSavedFollowsItsTable() {
        open("<!doctype html><title>page</title>")
        class Row(val name: String, val html: String, val then: () -> Unit = {}, val aged: Long = 0, val says: Boolean)
        val a = "document.getElementById('a')"
        val rows = listOf(
            Row("typedAndSentEmptied", "<input id=\"a\">", { type(a, "milk"); clear(a) }, says = true),
            Row("typedThenLeft", "<input id=\"a\">", { type(a, "milk"); eval("$a.blur()") }, aged = 20_000, says = true),
            Row("typedAndSentEmptiedLongAgo", "<input id=\"a\">", { type(a, "milk"); clear(a) }, aged = 20_000, says = false),
            Row("pageFocusedNothingTyped", "<input id=\"a\">", { eval("$a.focus()") }, says = false),
            Row("pageOwnWrite", "<input id=\"a\">", { eval(pageOwnEvents(a)) }, says = false),
            Row("unreadableFrameFocus", "<iframe id=\"a\" sandbox srcdoc=\"<input>\"></iframe>", { eval("$a.focus()") }, says = true),
        )
        for (row in rows) {
            fresh(row.html)
            // The bridge's key time outlasts a document, so each row counts only its own.
            val started = SystemClock.elapsedRealtime()
            row.then()
            Thread.sleep(300)
            val keyed = onMain { bridge.keyAt }?.let { it >= started && it > SystemClock.elapsedRealtime() + row.aged - AppPage.TOUCH_WINDOW_MILLIS } == true
            val use = runBlocking(Dispatchers.Main) { AppPage.readUse(view) }
            assertEquals("${row.name}: $use, key $keyed", row.says, AppPage.using(keyed, use, onMain { bridge.edited }))
        }
    }

    /**
     * Android only, where the page script reports the person's edits over the bridge: the first
     * edit in a document is heard once, and later ones as keys at most once a second, from a frame
     * of the app's own origin too. A value the page sets, its focus() and the events it
     * dispatches send nothing, and a new document starts unedited.
     */
    @Test
    fun testAndroidOnlyAnEditIsHeardOncePerDocumentFromItsFramesToo() {
        open("<!doctype html><title>page</title>")
        fresh("<input id=\"a\"><iframe id=\"frame\" src=\"field.html\"></iframe>")
        eval(pageOwnEvents("document.getElementById('a')"))
        Thread.sleep(1_000)
        assertEquals("the page's own moves", 0, edits + keys)
        assertFalse(onMain { bridge.edited })
        assertNull(onMain { bridge.keyAt })

        type("document.getElementById('a')", " and eggs")
        waitFor("the edit") { edits == 1 }
        assertTrue(onMain { bridge.edited })
        val first = onMain { bridge.keyAt }!!
        type("document.getElementById('a')", ", flour")
        type("document.getElementById('a')", ", sugar")
        Thread.sleep(1_100)
        assertEquals("once per document", 1, edits)
        assertEquals("no key within a second of the edit", 0, keys)
        type("document.getElementById('a')", ", butter")
        waitFor("a key, a second on") { keys == 1 }
        assertTrue("the key time moved", onMain { bridge.keyAt }!! > first)

        // A new document, whose frame's edit comes through the main frame.
        fresh("<iframe id=\"frame\" src=\"field.html\"></iframe>")
        assertFalse("a new document starts unedited", onMain { bridge.edited })
        waitFor("the frame") { eval("String(!!document.getElementById('frame').contentDocument?.getElementById('f'))") == "true" }
        type("document.getElementById('frame').contentDocument.getElementById('f')", "milk")
        waitFor("the frame's edit") { edits == 2 }
        assertTrue(onMain { bridge.edited })
    }
}
