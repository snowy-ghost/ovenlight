package com.snowyghost.ovenlight

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityManager
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.snowyghost.ovenlight.MediaCapturePolicy.MediaCaptureType
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.net.URI
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowToast

/** A page that asks in a loop, through its capture questions, download sheets or trips to another site, can't trap the person. */
@RunWith(AndroidJUnit4::class)
class PageLoopTests {
    private val activityController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val activity = activityController.get()
    private val job = Job()
    private val scope = CoroutineScope(job)
    private val app = WebApp(name = "Recipe Box", startURL = URI("https://recipes.e2e.ts.net/"))
    private val lifecycle = AppLifecycle(scope, { 0L }, setAway = {}, stopCapture = {}, closeNodes = {}, cameToFront = {})
    private val capture = PageCapture(
        app, ownersHosts = { emptySet() }, isLocked = { false }, isOnScreen = { true }, mayRaise = { edges.mayRaise }, covered = OvenlightCovers::up, scope = scope,
        permissions = { _, _, done -> done(true) }, holds = { true }, stillCapturing = { _ -> false }, destroy = {},
    )
    private var downloadsStopped = 0

    /** One of Ovenlight's own surfaces is up over the page: the app's menu, as [cover] composes it. */
    private var menuUp by mutableStateOf(false)
    private val locked = MutableStateFlow(false)

    /** The page is the one on screen; a pool page kept off screen runs its script all the same. */
    @Volatile private var onScreen = true
    private val view = PageWebView(activity)

    private fun pageEdges(context: Context = activity) = PageEdges(
        app, view, context, scope, locked, lifecycle, capture, isShown = { onScreen }, covered = OvenlightCovers::up,
        home = {}, stopDownloads = { downloadsStopped += 1 }, controlHosts = { NavigationPolicy.tailscalePages },
        inStarter = { false },
    )

    private val edges: PageEdges = pageEdges()

    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun grantOverlayHiding() {
        // The manifest's normal permission, which Robolectric doesn't grant by itself.
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
    }

    @After
    fun tearDown() = job.cancel()

    private fun pass(millis: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(millis))

    /** The page's main frame going to [to], by a tap or by itself, or as a redirect; a [method] other than GET reaches only [PageEdges.mainFrameRequested]. */
    private class Trip(private val to: String, private val tapped: Boolean = false, private val redirect: Boolean = false, private val method: String = "GET") : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(to)
        override fun isForMainFrame() = true
        override fun isRedirect() = redirect
        override fun hasGesture() = tapped
        override fun getMethod() = method
        override fun getRequestHeaders(): Map<String, String> = emptyMap()
    }

    private fun go(to: String, tapped: Boolean = false) = edges.shouldOverrideUrlLoading(Trip(to, tapped))

    /** A tapped link to the app's own sign-in, which its server redirects to [to]. */
    private fun signIn(to: String) {
        go("https://recipes.e2e.ts.net/sign-in", tapped = true)
        edges.mainFrameRequested(Trip("https://recipes.e2e.ts.net/sign-in"))
        edges.shouldOverrideUrlLoading(Trip(to, redirect = true))
    }

    /** A form's POST to [to] going out, as WebView names it only to shouldInterceptRequest, with Chromium's gesture when [tapped]. */
    private fun post(to: String, tapped: Boolean) = edges.mainFrameRequested(Trip(to, tapped, method = "POST"))

    /** The app's own page asking for the camera. */
    private class AskForCamera : PermissionRequest() {
        var denied = false
        var denials = 0
        override fun getOrigin(): Uri = Uri.parse("https://recipes.e2e.ts.net")
        override fun getResources() = arrayOf(RESOURCE_VIDEO_CAPTURE)
        override fun grant(resources: Array<out String>) = Unit
        override fun deny() {
            denied = true
            denials += 1
        }
    }

    /**
     * A page's alert or confirm, as WebView hands it on, and its answer once it has one: true for
     * OK. [JsResult]'s constructor and its answer are hidden from apps, so Robolectric's real
     * class is reached by reflection.
     */
    private fun jsResult(): Pair<JsResult, () -> Boolean?> {
        val type = Class.forName("android.webkit.JsResult")
        var answer: Boolean? = null
        lateinit var result: JsResult
        val receiver = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Class.forName("android.webkit.JsResult\$ResultReceiver"))) { _, _, _ ->
            answer = type.getMethod("getResult").invoke(result) as Boolean
            null
        }
        result = type.getConstructor(receiver.javaClass.interfaces.first()).newInstance(receiver) as JsResult
        return result to { answer }
    }

    /** A page's alert: whether it has been answered. */
    private fun alert(message: String, from: String = "https://recipes.e2e.ts.net/"): () -> Boolean {
        val (result, answer) = jsResult()
        edges.chrome.onJsAlert(WebView(activity), from, message, result)
        return { answer() != null }
    }

    /** A page's confirm: its answer, once it has one. */
    private fun confirm(message: String, from: String = "https://recipes.e2e.ts.net/"): () -> Boolean? {
        val (result, answer) = jsResult()
        edges.chrome.onJsConfirm(WebView(activity), from, message, result)
        return answer
    }

    /** A page's alert and confirm name the frame of another site that raised them, as the camera question does, and the app when its own page did. */
    @Test
    fun testAPagesDialogsNameTheFrameThatRaisedThem() {
        for ((from, host) in listOf(
            "https://recipes.e2e.ts.net/" to null, "https://ads.example.com/banner" to "ads.example.com",
            "https://recipes.e2e.ts.net:8443/" to "recipes.e2e.ts.net:8443",
        )) {
            alert("Hi", from)
            assertEquals(from, host, (edges.dialog.value as PageEdges.Dialog.Alert).otherHost)
            edges.dismiss(edges.dialog.value!!)
            confirm("Sure?", from)
            assertEquals(from, host, (edges.dialog.value as PageEdges.Dialog.Confirm).otherHost)
            edges.dismiss(edges.dialog.value!!)
        }
    }

    /**
     * A frame is named as the app only when its origin can be read and is the app's own: one
     * whose address can't be read, or names no host, is "a frame in" the app, and a blob URL is
     * of the page that made it.
     */
    @Test
    fun testAFrameWithNoReadableOriginIsNamedAsAFrameOfTheApp() {
        for ((from, host) in listOf(
            "data:text/html,<script>alert(1)</script>" to NavigationPolicy.UNNAMED_FRAME,
            "data:text/html,%3Cscript%3Ealert(1)%3C/script%3E" to NavigationPolicy.UNNAMED_FRAME,
            "about:srcdoc" to NavigationPolicy.UNNAMED_FRAME,
            "about:blank" to NavigationPolicy.UNNAMED_FRAME,
            "blob:https://ads.example.com/1234" to "ads.example.com",
            "blob:https://recipes.e2e.ts.net/1234" to null,
        )) {
            alert("Hi", from)
            assertEquals(from, host, (edges.dialog.value as PageEdges.Dialog.Alert).otherHost)
            edges.dismiss(edges.dialog.value!!)
        }
    }

    /**
     * What a page raises (a dialog, a tab, another app, a file pick, a download, the microphone)
     * goes over its own screen, never under a menu, dialog or sheet of Ovenlight's own, such as
     * the invite composer or the feedback sheet, which could be taken for Ovenlight's. The
     * person's own answers to the page's questions still work, whatever came up since.
     */
    @Test
    fun testAPageCantPresentOverASheetOfOvenlightsOwn() {
        composeRule.setContent { Cover() }
        cover(true)
        val answered = alert("Enter your password")
        assertNull("no alert over the menu", edges.dialog.value)
        assertTrue("answered at once, with its fallback", answered())
        go("https://accounts.example.com/sign-in")
        go("https://example.com/", tapped = true)
        go("tel:+15555550100", tapped = true)
        go("mailto:sam@example.com", tapped = true)
        assertEquals("no tab and no other app", 0, opened())
        assertNull("nor a question about one", edges.dialog.value)
        val files = Files()
        edges.chrome.onShowFileChooser(WebView(activity), files, ImageInput())
        assertEquals("a file input is answered with nothing", 1, files.answers)
        assertFalse("nor a download", edges.mayDownload)

        cover(false)
        assertTrue(edges.mayDownload)
        go("tel:+15555550100", tapped = true)
        assertEquals("with the menu gone, the dialer opens", 1, opened())
        edges.inFront()
        touch()
        go("https://example.com/", tapped = true)
        assertEquals(1, opened())
        edges.inFront()

        go("mailto:sam@example.com", tapped = true)
        val asked = edges.dialog.value as PageEdges.Dialog.OpenElsewhere
        cover(true)
        edges.open(asked)
        assertEquals("the person's answer is theirs", 1, opened())
    }

    /** Ovenlight's own apps.json, with bytes a picker's answer could reach. */
    private fun ownFile() = File(activity.filesDir, "Ovenlight/apps.json").apply {
        parentFile!!.mkdirs()
        writeText("""{"apps":[]}""")
    }

    /** Waits, for up to four seconds, until [done]: an answer let through goes to the page off the main thread. */
    private fun waitFor(done: () -> Boolean) {
        var waits = 0
        while (!done() && waits++ < 400) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    /**
     * A file input's answer from the document picker is another app's document or nothing: a
     * file URI would have Ovenlight read its own files for the page.
     */
    @Test
    fun testAPickerAnswerThatIsAFileURIGivesThePageNothing() {
        val own = ownFile()
        val files = Files()
        edges.chrome.onShowFileChooser(WebView(activity), files, DocumentInput())
        val asked = shadowOf(activity).nextStartedActivityForResult
        shadowOf(activity).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(Uri.fromFile(own)))
        waitFor { files.answers > 0 }
        assertNull("nothing of Ovenlight's own", files.value)
        assertEquals(1, files.answers)
        assertFalse(activity.isAnotherAppsDocument(Uri.parse("content://com.snowyghost.ovenlight.downloads/shelf/a.pdf")))
        assertTrue(activity.isAnotherAppsDocument(Uri.parse("content://com.android.externalstorage.documents/document/primary%3Aa.pdf")))
    }

    /** A user id before Ovenlight's own authority, which the resolver drops, still names Ovenlight's provider. */
    @Test
    fun testAUserIDBeforeOvenlightsAuthorityIsStillOvenlights() {
        assertFalse(activity.isAnotherAppsDocument(Uri.parse("content://0@com.snowyghost.ovenlight.downloads/shelf/a.pdf")))
        assertTrue(activity.isAnotherAppsDocument(Uri.parse("content://10@com.android.externalstorage.documents/document/primary%3Aa.pdf")))
    }

    /** A save whose picker answers with a file URI writes nothing there and says it couldn't save. */
    @Test
    fun testASaveTargetThatIsAFileURIIsNotWritten() {
        val own = ownFile()
        val written = ByteArrayOutputStream()
        shadowOf(activity.applicationContext.contentResolver).registerOutputStream(Uri.fromFile(own), written)
        val download = File(activity.cacheDir, "report.csv").apply { writeText("a,b\n") }
        SaveDocument.launch(activity, download, lifecycle, scope, locked)
        val asked = shadowOf(activity).nextStartedActivityForResult
        shadowOf(activity).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(Uri.fromFile(own)))
        waitFor { ShadowToast.getTextOfLatestToast() != null || written.size() > 0 }
        assertEquals("nothing written to Ovenlight's own file", 0, written.size())
        assertEquals(activity.getString(R.string.download_save_failed, "report.csv"), ShadowToast.getTextOfLatestToast())
    }

    /** A file input's callback, counting its answers, and the last one. */
    private class Files : ValueCallback<Array<Uri>> {
        @Volatile var answers = 0
        @Volatile var value: Array<Uri>? = null
        override fun onReceiveValue(value: Array<Uri>?) {
            answers += 1
            this.value = value
        }
    }

    /** A file input for a PDF, which goes to the document picker. */
    private class DocumentInput : ImageInput() {
        override fun getAcceptTypes() = arrayOf("application/pdf")
    }

    /** An image input, which asks where its file comes from. */
    private open class ImageInput : WebChromeClient.FileChooserParams() {
        override fun getMode() = MODE_OPEN
        override fun getAcceptTypes() = arrayOf("image/*")
        override fun isCaptureEnabled() = false
        override fun getTitle(): CharSequence? = null
        override fun getFilenameHint(): String? = null
        override fun createIntent() = Intent()
    }

    /** The app's menu, one of Ovenlight's own surfaces, while [menuUp]. */
    @Composable
    private fun Cover() {
        if (menuUp) RoundedMenu(expanded = true, onDismissRequest = {}) { Text("Reload") }
    }

    private fun cover(up: Boolean) {
        menuUp = up
        composeRule.waitForIdle()
        assertEquals(up, OvenlightCovers.up)
    }

    /** The tabs and other activities opened since the last look. */
    private fun opened() = generateSequence { shadowOf(activity).nextStartedActivity }.count()

    /**
     * Each download sheet counts in a run with the page's dialogs: past three in a row, each
     * within a second of the last one closing, the next offers the way out however long each
     * was read, and taking it stops the page's downloads too, until a reload or a reopen.
     */
    @Test
    fun testDownloadSheetsInARowOfferTheWayOut() {
        repeat(3) {
            assertFalse(edges.nextInRun())
            pass(20_000)
            edges.closedInRun()
            pass(900)
        }
        assertTrue("the fourth in a row", edges.nextInRun())
        edges.quietDialogs()
        assertTrue(edges.quiet)
        assertEquals("its downloads stop, and its waiting files go", 1, downloadsStopped)
        edges.allowDialogsAgain()
        assertFalse("a reload or a reopen lifts it", edges.quiet)

        repeat(10) {
            edges.closedInRun()
            pass(2_000)
            assertFalse("files a few seconds apart never offer it", edges.nextInRun())
        }
    }

    /**
     * A trip to another site opens at once only on a tap within the person's touch, as a
     * sign-in's tap that the app's own address redirects outside does. With no touch, or past
     * its window, a page's move by itself, its redirect, its script's click or its POST asks
     * first, naming the address, since a site in the tab can send the person on to another app
     * unasked.
     */
    @Test
    fun testATripOpensUnaskedOnlyOnATouchedTap() {
        touch()
        pass(773)
        signIn("https://accounts.example.com/sign-in")
        assertEquals("a sign-in's tap, then its redirect", 1, opened())
        pass(10_000)
        edges.inFront()

        val untouched = listOf<Pair<String, () -> Unit>>(
            "a move by itself" to { go("https://example.com/by-itself") },
            "a redirect" to { edges.shouldOverrideUrlLoading(Trip("https://example.com/redirect", redirect = true)) },
            "a script's click" to { go("https://example.com/click", tapped = true) },
            "a POST" to { edges.pageStarted("https://example.com/post") },
        )
        for ((name, trip) in untouched) {
            trip()
            askedFirst("$name with no touch")
        }
        touch()
        go("https://example.com/timer")
        askedFirst("a script's timer after a touch")
        touch()
        pass(10_000)
        go("https://example.com/click", tapped = true)
        askedFirst("a script's click past the touch")
    }

    /**
     * A redirect out of the app is the person's only when the request that started its chain
     * was: a tapped link to the app's own sign-in opens on its first hop out, but a script's move
     * to the app's own address that redirects out asks after a scroll, as its move straight
     * there would, and so does a reload's once the tapped page has committed, or a step back's
     * after a tapped link that never committed.
     */
    @Test
    fun testARedirectOutIsThePersonsOnlyWhenItsChainStartedWithATap() {
        scroll()
        go("https://recipes.e2e.ts.net/out")
        edges.shouldOverrideUrlLoading(Trip("https://other.example/", redirect = true))
        askedFirst("a scroll, then a script's own-path move that redirects out")
        touch()
        signIn("https://accounts.example.com/sign-in")
        assertEquals("a tapped link whose first hop redirects out", 1, opened())
        edges.inFront()
        pass(2_000)
        touch()
        go("https://recipes.e2e.ts.net/a", tapped = true)
        go("https://recipes.e2e.ts.net/out")
        edges.shouldOverrideUrlLoading(Trip("https://other.example/", redirect = true))
        askedFirst("a script's own move after a tapped one starts a chain of its own")
        touch()
        go("https://recipes.e2e.ts.net/a", tapped = true)
        edges.pageStarted("https://recipes.e2e.ts.net/a")
        edges.shouldOverrideUrlLoading(Trip("https://other.example/", redirect = true))
        askedFirst("a reload's redirect once the tapped page has committed")
        touch()
        go("https://recipes.e2e.ts.net/report.pdf", tapped = true)
        edges.mainFrameRequested(Trip("https://recipes.e2e.ts.net/report.pdf"))
        // A download, which never commits, then a step back WebView offers only to shouldInterceptRequest.
        edges.mainFrameRequested(Trip("https://recipes.e2e.ts.net/before"))
        edges.shouldOverrideUrlLoading(Trip("https://other.example/", redirect = true))
        askedFirst("a step back's redirect after a tapped link that never committed")
    }

    /**
     * A form's POST, which WebView names only to shouldInterceptRequest, gets its answer out of
     * the app unasked only when Chromium gave it the gesture and the page was tapped within the
     * window: after a scroll it asks, as does one with no gesture after a tap (once Chromium's
     * activation from the tap has run out, about 5 s).
     */
    @Test
    fun testAPostsAnswerIsThePersonsOnlyAfterATap() {
        scroll()
        post("https://recipes.e2e.ts.net/send", tapped = true)
        edges.shouldOverrideUrlLoading(Trip("https://other.example/", redirect = true))
        askedFirst("a POST after a scroll")
        touch()
        post("https://recipes.e2e.ts.net/send", tapped = true)
        edges.shouldOverrideUrlLoading(Trip("https://other.example/", redirect = true))
        assertEquals("a tapped POST", 1, opened())
        edges.inFront()
        pass(2_000)
        touch()
        post("https://recipes.e2e.ts.net/send", tapped = false)
        edges.shouldOverrideUrlLoading(Trip("https://other.example/", redirect = true))
        askedFirst("a POST with no gesture after a tap")
        touch()
        post("https://other.example/send", tapped = true)
        edges.pageStarted("https://other.example/send")
        assertEquals("a tapped POST straight to another site", 1, opened())
    }

    /** A fling comes up far from where it went down, so it's no tap: a gestured link after one asks. */
    @Test
    fun testAFlingIsNoTap() {
        scroll(millis = 60)
        assertNotNull("still a touch", view.lastTouch)
        go("https://example.com/", tapped = true)
        askedFirst("a gestured link after a fling")
    }

    /** Enter on a focused link is the person's as a tap is, and so are Space and the center button. */
    @Test
    fun testAKeyOnALinkCountsAsATap() {
        for (key in listOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DPAD_CENTER)) {
            pass(10_000)
            view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
            view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
            go("https://example.com/$key", tapped = true)
            assertEquals("key $key", 1, opened())
            edges.inFront()
        }
        pass(10_000)
        view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A))
        go("https://example.com/a", tapped = true)
        askedFirst("another key")
    }

    /**
     * With an accessibility service on, whose clicks reach the page with no touch, a link with
     * Chromium's gesture opens with no tap, but a POST's answer still takes one.
     */
    @Test
    fun testAnAccessibilityServiceStandsInForTheTapOnLinksOnly() {
        shadowOf(activity.getSystemService(AccessibilityManager::class.java)).setEnabled(true)
        go("https://example.com/", tapped = true)
        assertEquals("a gestured link", 1, opened())
        edges.inFront()
        pass(2_000)
        go("https://example.com/by-itself")
        askedFirst("still not a move by itself")
        post("https://recipes.e2e.ts.net/send", tapped = true)
        edges.shouldOverrideUrlLoading(Trip("https://other.example/", redirect = true))
        askedFirst("a POST's answer")
    }

    /** The trip asked first, naming its address, and opened nothing; the question then goes. */
    private fun askedFirst(message: String) {
        assertEquals(message, 0, opened())
        val asked = edges.dialog.value as PageEdges.Dialog.OpenSite
        assertEquals(message, NavigationPolicy.target(asked.url), asked.message)
        edges.dismiss(asked)
        pass(2_000)
    }

    /**
     * The dialogs the person stopped stay stopped as the page comes back from a Custom Tab it
     * opened: only opening the app from the launcher turns them back on, through
     * [AppPage.reopened] (on a device, testOnlyAReopenFromTheLauncherTurnsStoppedDialogsBackOn).
     */
    @Test
    fun testStoppedDialogsComeBackOnlyFromTheLauncher() {
        repeat(3) {
            touch()
            go("https://example.com/?$it", tapped = true)
            assertEquals(1, opened())
            pass(5_000)
            edges.inFront()
            pass(15)
        }
        touch()
        go("https://example.com/?3", tapped = true)
        val asked = edges.dialog.value as PageEdges.Dialog.OpenSite
        // Stopped as its tab opens, as "Open" does with the way out ticked.
        edges.quietDialogs()
        edges.open(asked)
        assertEquals("its tab opens", 1, opened())
        pass(5_000)
        edges.inFront()
        assertTrue("back from its tab, the dialogs stay stopped", edges.quiet)
        go("https://example.com/?4")
        assertEquals("and its trips with them", 0, opened())
        edges.allowDialogsAgain()
        assertFalse("an open from the launcher turns them back on", edges.quiet)
    }

    /**
     * The page's trips to another site count in the run too, one at a time: a sign-in's tap and
     * redirect opens its tab as ever, but a page that sends the person off again on their first
     * touch as each tab closes is asked about from the fourth, with the way out, which stops its
     * trips as well.
     */
    @Test
    fun testTripsToAnotherSiteInARowOfferTheWayOut() {
        touch()
        signIn("https://accounts.example.com/sign-in")
        assertEquals("a sign-in's redirect opens", 1, opened())
        go("https://example.com/?1", tapped = true)
        assertEquals("one at a time", 0, opened())
        repeat(2) {
            pass(5_000)
            edges.inFront()
            pass(15)
            touch()
            go("https://example.com/?again", tapped = true)
            assertEquals(1, opened())
        }
        edges.inFront()
        touch()
        go("https://example.com/?3", tapped = true)
        assertEquals("the fourth in a row asks first", 0, opened())
        val asked = edges.dialog.value as PageEdges.Dialog.OpenSite
        assertTrue(asked.offersQuiet)
        go("https://example.com/?4")
        assertSame("and isn't replaced", asked, edges.dialog.value)
        go("https://example.com/tapped", tapped = true)
        assertEquals("nor does a tapped link, which a script can click", 0, opened())
        assertSame(asked, edges.dialog.value)

        edges.quietDialogs()
        edges.dismiss(asked)
        go("https://example.com/?5")
        assertEquals("stopped, the page goes nowhere", 0, opened())
        assertNull(edges.dialog.value)
        edges.allowDialogsAgain()
        pass(2_000)
        touch()
        go("https://example.com/?6", tapped = true)
        assertEquals("a reload or a reopen lifts it", 1, opened())
    }

    /**
     * WebView names a redirect to another site it was told to stop to the page's callbacks as
     * well, and a POST only there: either way one navigation is one trip, and each goes as one,
     * so the run, the way out and one tab at a time hold for them too.
     */
    @Test
    fun testATripWebViewNamesTwiceOpensOnce() {
        touch()
        signIn("https://accounts.example.com/sign-in")
        edges.pageStarted("https://accounts.example.com/sign-in")
        edges.pageFinished("https://accounts.example.com/sign-in")
        assertEquals("a sign-in's redirect opens once", 1, opened())
        edges.pageStarted("https://example.com/post")
        assertEquals("a POST is a trip, one at a time", 0, opened())

        pass(5_000)
        edges.inFront()
        go("https://accounts.example.com/again", tapped = true)
        edges.pageFinished("https://accounts.example.com/again")
        assertEquals("a tapped one opens once too", 1, opened())
    }

    /**
     * A script can click a call link without end, once it has a tap: the dialer opens for the
     * first few, each counted in the run, and the fourth in a row asks first, with the way out.
     */
    @Test
    fun testCallLinksCountWithThePagesDialogs() {
        repeat(3) {
            go("tel:+15555550100", tapped = true)
            assertEquals("the dialer asks before a call", 1, opened())
        }
        go("tel:+15555550100", tapped = true)
        assertEquals("the fourth in a row asks first", 0, opened())
        val asked = edges.dialog.value as PageEdges.Dialog.FromPage
        assertTrue(asked.offersQuiet)

        edges.quietDialogs()
        edges.dismiss(asked)
        go("tel:+15555550100", tapped = true)
        go("mailto:sam@example.com", tapped = true)
        assertEquals("stopped, the page opens no other app", 0, opened())
        assertNull("nor asks", edges.dialog.value)
    }

    /**
     * A tapped link to another site counts in the run as the page's own trips do: a script that
     * clicks one on the person's touch as each tab closes is asked about from the fourth, and once the person stops
     * the page, no site opens, nor an intent: link's page.
     */
    @Test
    fun testSiteLinksCountWithThePagesDialogs() {
        repeat(3) {
            touch()
            go("https://example.com/", tapped = true)
            assertEquals(1, opened())
            edges.inFront()
        }
        touch()
        go("https://example.com/", tapped = true)
        assertEquals("the fourth in a row asks first", 0, opened())
        val asked = edges.dialog.value as PageEdges.Dialog.OpenSite
        edges.quietDialogs()
        edges.dismiss(asked)
        go("https://example.com/", tapped = true)
        go("intent://example.com/#Intent;scheme=https;end", tapped = true)
        assertEquals("stopped, the page opens no other site", 0, opened())
        assertNull("nor asks", edges.dialog.value)
    }

    /** A script's click on a FaceTime link asks first, as any other app's does: only a call goes to the dialer unasked. */
    @Test
    fun testAFaceTimeLinkAsksFirst() {
        for (link in listOf("facetime-audio:someone@example.com", "facetime:someone@example.com")) {
            go(link, tapped = true)
            assertEquals("$link opened with no ask", 0, opened())
            val asked = edges.dialog.value as PageEdges.Dialog.OpenElsewhere
            assertEquals("\u201C$link\u201D", asked.message)
            edges.dismiss(asked)
            pass(2_000)
        }
    }

    /** A navigation with no address is refused, as one past every check that follows would be. */
    @Test
    fun testANavigationWithNoAddressIsRefused() {
        touch()
        assertTrue("stopped", go("", tapped = true))
        assertEquals(0, opened())
        assertNull("nothing to ask about", edges.dialog.value)
    }

    /** Other apps and the page's tabs open in tasks of their own, so Recents never brings one back under Ovenlight's card past the unlock. */
    @Test
    fun testOtherAppsAndSitesOpenInTasksOfTheirOwn() {
        for (link in listOf("tel:+15555550100", "https://example.com/")) {
            touch()
            go(link, tapped = true)
            val started = shadowOf(activity).nextStartedActivity
            assertTrue(link, started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            edges.inFront()
        }
    }

    /** An intent: link to a web page opens it as a plain link to it does, through the same checks. */
    @Test
    fun testAnIntentLinkToAWebPageIsThatPage() {
        go("intent://login.tailscale.com/a/abc#Intent;scheme=https;package=com.android.chrome;end", tapped = true)
        go("intent://192.168.1.1/apply.cgi#Intent;scheme=http;end", tapped = true)
        assertEquals(0, opened())
        assertNull("nothing to ask about", edges.dialog.value)
        touch()
        go("intent://example.com/#Intent;scheme=https;package=com.android.chrome;end", tapped = true)
        val started = shadowOf(activity).nextStartedActivity
        assertEquals("https://example.com/", started.dataString)
        assertNull("in Ovenlight's tab, not the app the link named", started.`package`)
    }

    /** The person's tap on the page, as WebView takes it. */
    private fun touch() {
        val now = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 1f, 1f, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(now, now + 80, MotionEvent.ACTION_UP, 1f, 1f, 0))
    }

    /** The person's scroll, or a fling's quicker one, down the page: it comes up far from where it went down. */
    private fun scroll(millis: Long = 300) {
        val now = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 100f, 800f, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(now, now + millis / 2, MotionEvent.ACTION_MOVE, 100f, 500f, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(now, now + millis, MotionEvent.ACTION_UP, 100f, 200f, 0))
    }

    private val composer = "https://claude.ai/new?q=hi"
    /** Claude's add-connector page for a connector on [tailnet], whose page's app is on e2e.ts.net. */
    private fun connectorAdd(tailnet: String = "e2e") =
        "https://claude.ai/customize/connectors?modal=add-custom-connector&connectorName=Ovenlight&connectorUrl=https%3A%2F%2Fclaude-y.$tailnet.ts.net%2Fmcp%2F123456"
    private val connectorAdd = connectorAdd()

    /** The app the last start named: Claude's, or none for the tab, since Robolectric has no browser to name. */
    private fun startedPackage(): String? = shadowOf(activity).nextStartedActivity.`package`

    /**
     * A link for Claude goes to Claude's app on a tap with the person's touch, as an explicit,
     * browsable intent in a task of its own. Without one it asks first, as any trip does
     * (testATripOpensUnaskedOnlyOnATouchedTap), and its Open hands to Claude only as the trip
     * would (testOpenSiteHandsToClaudeOnlyAsItsTripWould).
     */
    @Test
    fun testOnlyATouchedTapHandsToClaude() {
        go(composer, tapped = true)
        askedFirst("a script's click with no touch")
        touch()
        go(composer, tapped = true)
        val started = shadowOf(activity).nextStartedActivity
        assertEquals("com.anthropic.claude", started.`package`)
        assertEquals(composer, started.dataString)
        assertTrue(started.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    /** A redirect carries no gesture even after a tap: Claude's app within the person's touch, the question with none. */
    @Test
    fun testARedirectHandsToClaudeOnlyAfterATouch() {
        edges.shouldOverrideUrlLoading(Trip(connectorAdd, redirect = true))
        askedFirst("no touch")
        touch()
        signIn(connectorAdd)
        assertEquals("com.anthropic.claude", startedPackage())
    }

    /** A touch just before the phone slept is hours old once it wakes, though uptime stood still: the page's tap then asks first. */
    @Test
    fun testATouchBeforeThePhoneSleptHandsNothingToClaude() {
        touch()
        ShadowSystemClock.simulateDeepSleep(Duration.ofHours(3))
        go(connectorAdd, tapped = true)
        askedFirst("a touch from before the sleep")
    }

    /** A box page's form POST, whose redirect reaches PageEdges only as the page starts: Claude's app within the touch that sent it, the question with none. */
    @Test
    fun testAPostsRedirectHandsToClaudeOnlyAfterATouch() {
        post("https://recipes.e2e.ts.net/connect", tapped = true)
        edges.pageStarted(connectorAdd)
        askedFirst("no touch")
        pass(3_000)
        touch()
        post("https://recipes.e2e.ts.net/connect", tapped = true)
        pass(2_000)
        edges.pageStarted(connectorAdd)
        assertEquals("com.anthropic.claude", startedPackage())
    }

    /**
     * A box's Connect Claude is a form POST its app node answers with a 303 to Claude's
     * add-connector page, which reaches PageEdges as the page starts, or as a redirect: a
     * connector on another node of the app's tailnet hands to Claude's app, one on another
     * tailnet takes the tab, within the same touch.
     */
    @Test
    fun testABoxsConnectRedirectHandsToClaudeOnlyOnItsOwnTailnet() {
        val arrivals = listOf<(String) -> Unit>({ edges.pageStarted(it) }, { edges.shouldOverrideUrlLoading(Trip(it, redirect = true)) })
        for ((index, arrive) in arrivals.withIndex()) {
            touch()
            post("https://recipes.e2e.ts.net/connect", tapped = true)
            arrive(connectorAdd("e2e"))
            assertEquals("$index: the app's own tailnet", "com.anthropic.claude", startedPackage())
            edges.inFront()
            pass(2_000)
            touch()
            post("https://recipes.e2e.ts.net/connect", tapped = true)
            arrive(connectorAdd("tail9999"))
            val started = shadowOf(activity).nextStartedActivity
            assertNull("$index: another tailnet takes the tab", started.`package`)
            assertEquals(connectorAdd("tail9999"), started.dataString)
            assertNull(edges.dialog.value)
            edges.inFront()
            pass(2_000)
        }
    }

    /** "Open" on a trip that asked first earns no touch of its own: Claude's app only when the trip itself would have gone there. */
    @Test
    fun testOpenSiteHandsToClaudeOnlyAsItsTripWould() {
        composeRule.setContent { Cover() }
        repeat(3) {
            touch()
            go("https://example.com/?$it", tapped = true)
            assertEquals(1, opened())
            edges.inFront()
        }
        touch()
        go(composer)
        edges.open(edges.dialog.value as PageEdges.Dialog.OpenSite)
        assertNull("a trip by itself: the tab", startedPackage())
        edges.inFront()
        touch()
        go(composer, tapped = true)
        edges.open(edges.dialog.value as PageEdges.Dialog.OpenSite)
        assertEquals("a touched tap: Claude's app", "com.anthropic.claude", startedPackage())
        edges.inFront()
        touch()
        go(composer, tapped = true)
        val asked = edges.dialog.value as PageEdges.Dialog.OpenSite
        cover(true)
        edges.open(asked)
        assertNull("one of Ovenlight's own over the page: the tab", startedPackage())
        cover(false)
    }

    /** A touch while one of Ovenlight's own surfaces is over the page isn't the person's on the page, so it hands nothing to Claude once the surface goes. */
    @Test
    fun testATouchUnderOvenlightsOwnIsntOnThePage() {
        composeRule.setContent { Cover() }
        cover(true)
        touch()
        assertNull(view.lastTouch)
        assertNull(view.lastTap)
        cover(false)
        go(composer, tapped = true)
        askedFirst("a touch under Ovenlight's own")
    }

    /** Without Claude's app, or with one that turns Ovenlight away, the link opens in the tab as any site's does. */
    @Test
    fun testClaudesAppMissingOrRefusingTakesTheTab() {
        for (error in listOf(ActivityNotFoundException(), SecurityException())) {
            val refusing = object : ContextWrapper(activity) {
                override fun startActivity(intent: Intent) {
                    if (intent.`package` == "com.anthropic.claude") throw error
                    super.startActivity(intent)
                }
            }
            touch()
            pageEdges(refusing).shouldOverrideUrlLoading(Trip(composer, tapped = true))
            val started = shadowOf(activity).nextStartedActivity
            assertNull(error.toString(), started.`package`)
            assertEquals(composer, started.dataString)
        }
    }

    /**
     * The capture question is one of the page's surfaces: as the page is taken away, the node's
     * screen coming over it say, it's answered no, once.
     */
    @Test
    fun testTheCaptureQuestionIsAnsweredNoOnceAsThePageIsTakenAway() {
        val request = AskForCamera()
        edges.chrome.onPermissionRequest(request)
        assertNotNull("asked", capture.prompt.value)
        edges.takenAway()
        assertNull("the question goes", capture.prompt.value)
        edges.takenAway()
        assertEquals("answered no, once", 1, request.denials)
    }

    /**
     * Ovenlight's camera question counts in the run with the page's dialogs, across the page's
     * own reloads, which forget a refusal: a page that reloads and asks again as each is refused
     * is offered the way out from the fourth, and taking it refuses the rest at once.
     */
    @Test
    fun testCameraQuestionsInARowOfferTheWayOut() {
        composeRule.setContent { CapturePrompt(capture, edges, app.name) }
        val quiet = "Don’t let this app show more dialogs"
        repeat(4) { n ->
            edges.chrome.onPermissionRequest(AskForCamera())
            composeRule.onNodeWithText("Allow Recipe Box to use the camera?").assertIsDisplayed()
            assertEquals("the way out, from the fourth", n == 3, composeRule.onAllNodesWithText(quiet).fetchSemanticsNodes().isNotEmpty())
            if (n == 3) composeRule.onNodeWithText(quiet).performClick()
            composeRule.onNodeWithText("Don’t allow").performClick()
            capture.documentChanged()
        }
        assertTrue(edges.quiet)
        val after = AskForCamera()
        edges.chrome.onPermissionRequest(after)
        assertTrue("stopped, the page is refused at once", after.denied)
        composeRule.onNodeWithText("Allow Recipe Box to use the camera?").assertDoesNotExist()
    }

    /**
     * The page's own dialog isn't Ovenlight's: once the person answers a page's alert, its next
     * one shows, though the first one's window is still going as the page asks again. Under
     * Ovenlight's own confirmation, one is still answered at once.
     */
    @Test
    fun testAPagesSecondAlertFollowsTheFirst() {
        var leaving by mutableStateOf(false)
        composeRule.setContent {
            PageEdgesLayer(edges, app.name)
            if (leaving) LeaveConfirmation("Sam", onDismiss = {}) {}
        }
        val first = alert("First alert")
        composeRule.onNodeWithText("First alert").assertIsDisplayed()
        composeRule.onNodeWithText("OK").performClick()
        assertTrue(first())
        val second = alert("Second alert")
        composeRule.waitForIdle()
        assertFalse("the person answers it, not Ovenlight at once", second())
        composeRule.onNodeWithText("Second alert").assertIsDisplayed()
        composeRule.onNodeWithText("OK").performClick()
        assertTrue(second())

        leaving = true
        composeRule.waitForIdle()
        val under = alert("Under the confirmation")
        assertTrue("answered at once, with its fallback", under())
        assertNull(edges.dialog.value)
    }

    /**
     * A page's alert isn't shown over the camera question, which a page's double tap could
     * reach once the alert closed; once the person has answered, the page may ask again.
     */
    @Test
    fun testAPagesAlertIsAnsweredAtOnceOverTheCameraQuestion() {
        composeRule.setContent {
            PageEdgesLayer(edges, app.name)
            CapturePrompt(capture, edges, app.name)
        }
        edges.chrome.onPermissionRequest(AskForCamera())
        composeRule.onNodeWithText("Allow Recipe Box to use the camera?").assertIsDisplayed()
        val over = alert("Tap twice to continue")
        assertTrue("answered at once, with its fallback", over())
        assertNull("not shown over the question", edges.dialog.value)

        composeRule.onNodeWithText("Don’t allow").performClick()
        val after = alert("Another question")
        composeRule.waitForIdle()
        assertFalse(after())
        composeRule.onNodeWithText("Another question").assertIsDisplayed()
    }

    /**
     * A download and a page's first camera request need Ovenlight in front, as its dialogs and
     * tabs do: its script keeps running while Ovenlight is in a picker or another app.
     */
    @Test
    fun testNoDownloadOrCameraRequestWhileOvenlightIsAway() {
        activityController.pause()
        assertFalse(edges.mayDownload)
        val away = AskForCamera()
        edges.chrome.onPermissionRequest(away)
        assertTrue("refused", away.denied)
        assertNull("and no question", capture.prompt.value)

        activityController.resume()
        assertTrue(edges.mayDownload)
        val back = AskForCamera()
        edges.chrome.onPermissionRequest(back)
        assertFalse(back.denied)
        assertEquals(MediaCaptureType.Camera, capture.prompt.value?.type)
    }

    /**
     * The person can see the page only on screen, with Ovenlight unlocked and visible, in front
     * or paused under another app's dialog: only then does its renderer's end count toward
     * stopping it ([RendererEnds]).
     */
    @Test
    fun testOnlyAPageThePersonCanSeeCountsItsRenderersEnd() {
        assertTrue(edges.visible)
        activityController.pause()
        assertTrue("paused but visible", edges.visible)
        assertFalse("nothing the page starts goes through meanwhile", edges.mayAct)
        activityController.stop()
        assertFalse("away in a picker or another app", edges.visible)
        activityController.start().resume()
        locked.value = true
        assertFalse("locked", edges.visible)
    }

    /**
     * After a page's confirm, what the page starts next goes through: a link to another site,
     * a file input's question and a camera question, each shown while the page's own dialog
     * before it may still be closing.
     */
    @Test
    fun testWhatAPageStartsAfterItsOwnDialogGoesThrough() {
        composeRule.setContent {
            PageEdgesLayer(edges, app.name)
            CapturePrompt(capture, edges, app.name)
        }
        fun confirmed() {
            pass(2_000)
            val answer = confirm("Go on?")
            composeRule.onNodeWithText("Go on?").assertIsDisplayed()
            composeRule.onNodeWithText("OK").performClick()
            assertEquals(true, answer())
            pass(2_000)
        }
        confirmed()
        touch()
        go("https://example.com/", tapped = true)
        assertEquals("a link to another site opens", 1, opened())
        edges.inFront()

        confirmed()
        val files = Files()
        edges.chrome.onShowFileChooser(WebView(activity), files, ImageInput())
        assertEquals("a file input asks where from", 0, files.answers)
        edges.dismiss(edges.dialog.value as PageEdges.Dialog.ChooseSource)
        assertEquals(1, files.answers)

        confirmed()
        edges.chrome.onPermissionRequest(AskForCamera())
        composeRule.onNodeWithText("Allow Recipe Box to use the camera?").assertIsDisplayed()
    }

    /** The page's downloads, which start only while [PageEdges.mayDownload] says so. */
    private fun downloads(): PageDownloads {
        val folder = File(activity.cacheDir, "downloads-${app.id}").apply { mkdirs() }
        return PageDownloads(
            app.id, app.startURL, folder, scope, mayStart = { edges.mayDownload },
            client = { OkHttpClient() }, freeBytes = { Long.MAX_VALUE / 2 },
        )
    }

    private fun PageDownloads.download(n: Int) {
        clicked("data:text/plain,$n", "$n.txt")
        onDownloadStart("data:text/plain,$n", "agent", null, "", 0)
    }

    /** The files waiting on the shelf, once [count] have come or the wait gives up. */
    private fun shelf(count: Int): List<String> {
        repeat(200) {
            if (DownloadShelf.waiting.value[app.id].orEmpty().size >= count) return@repeat
            Thread.sleep(10)
        }
        return DownloadShelf.waiting.value[app.id].orEmpty().map { it.file.name }.sorted()
    }

    private fun emptyShelf() = DownloadShelf.waiting.value[app.id].orEmpty().forEach { DownloadShelf.remove(app.id, it) }

    /**
     * A download may start under the page's own dialog, as under its download sheet: neither is
     * Ovenlight's own. Under Ovenlight's own menu, none does.
     */
    @Test
    fun testADownloadStartsUnderThePagesOwnDialog() {
        composeRule.setContent { Cover() }
        alert("Your export is on its way")
        assertTrue("the page's dialog is up", edges.dialog.value is PageEdges.Dialog.FromPage)
        assertTrue("under the page's own dialog", edges.mayDownload)
        cover(true)
        assertFalse("under Ovenlight's own menu", edges.mayDownload)
    }

    /**
     * No download starts under a menu, dialog or sheet of Ovenlight's own: a script's navigation
     * to a file spends data for a page the person isn't looking at. With it gone, one starts.
     */
    @Test
    fun testNoDownloadStartsUnderASheetOfOvenlights() {
        val downloads = downloads()
        composeRule.setContent { Cover() }
        cover(true)
        downloads.download(1)
        Thread.sleep(200)
        assertEquals("a download started under a sheet", emptyList<String>(), DownloadShelf.waiting.value[app.id].orEmpty().map { it.file.name })
        cover(false)
        downloads.download(2)
        assertEquals("the download didn't start with the page on top", listOf("2.txt"), shelf(1))
        emptyShelf()
    }

    /**
     * A page the pool keeps off screen starts no download, under a sheet of Ovenlight's own
     * (another page's included) or not: the one on screen only does.
     */
    @Test
    fun testNoDownloadStartsOffScreenUnderAnotherPagesShareSheet() {
        val downloads = downloads()
        composeRule.setContent { Cover() }
        onScreen = false
        cover(true)
        downloads.download(1)
        cover(false)
        downloads.download(2)
        Thread.sleep(200)
        assertEquals("a page off screen downloaded", emptyList<String>(), DownloadShelf.waiting.value[app.id].orEmpty().map { it.file.name })
        onScreen = true
        downloads.download(3)
        assertEquals("the one on screen downloads", listOf("3.txt"), shelf(1))
        emptyShelf()
    }
}
