package com.snowyghost.ovenlight

import android.accessibilityservice.AccessibilityServiceInfo
import android.animation.ValueAnimator
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inspector.WindowInspector
import android.webkit.WebResourceResponse
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewCompat
import java.net.URI
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * An app's page open in the real activity, under the lock and across a trip out. The page is
 * local (loadDataWithBaseURL on the app's own origin), loaded into the app's own view, so the
 * lock, the pool and the lifecycle are Ovenlight's own.
 */
@RunWith(AndroidJUnit4::class)
class OpenPageTests {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val model get() = OvenlightApp.model
    private lateinit var scenario: ActivityScenario<MainActivity>
    private lateinit var app: WebApp
    private lateinit var page: AppPage

    /** The shared model's lock delay, kept long here so the trips out don't lock on return. */
    private var lockAfter: Int? = null

    /** Whether [setUp] named the owner's tailnet, which [tearDown] then forgets. */
    private var namedTheTailnet = false

    /** The composer pages loaded so far, which number their titles (see [loadComposerPage]). */
    private var composerLoads = 0

    /** Unlocks as a fingerprint would. */
    private val fingerprint = object : Authenticator {
        override suspend fun authenticate() = Authenticator.Result.Success
    }

    private val html = """
        <!doctype html><meta name=viewport content='width=device-width, initial-scale=1'>
        <title>ready</title><body style='margin:0;padding-top:120px;font-size:24px'>
        <h1>Page under the lock</h1>
        <input id=field aria-label='Page field' style='font-size:24px;width:80%'>
        <input id=when type=date value='2026-03-05' aria-label='Page date' style='font-size:24px;width:80%;margin-top:24px'>
        <input id=tint type=color value='#336699' aria-label='Page color' style='display:block;width:120px;height:60px;margin-top:24px'>
        <closed-date id=inner style='display:block;margin-top:24px'></closed-date>
        <select id=pick aria-label='Page choice' style='position:fixed;left:10%;width:80%;top:70%;height:96px;font-size:32px'>
          <option>Alpha option</option><option>Beta option</option><option>Gamma option</option>
        </select>
        <script>
          window.loadedAt = Math.random();
          window.keys = 0;
          window.ticks = 0;
          addEventListener('keydown', () => { window.keys++; }, true);
          setInterval(() => { window.ticks++; }, 100);
          // Out of every script's reach but the page's own, as a web component's input can be.
          customElements.define('closed-date', class extends HTMLElement {
            constructor() {
              super();
              window.closedDate = Object.assign(document.createElement('input'), { type: 'date', value: '2026-03-05' });
              window.closedDate.style.cssText = 'font-size:24px;width:100%';
              this.attachShadow({ mode: 'closed' }).append(window.closedDate);
            }
          });
        </script>
    """.trimIndent()

    @Before
    fun setUp() {
        webViewReady()
        runBlocking { model.lock.unlock(fingerprint) }
        lockAfter = model.lock.lockAfterSeconds
        model.lock.lockAfterSeconds = 300
        // The pill's one-time tip would take the first tap.
        PreferencesStore(instrumentation.targetContext).putBoolean(ChromeController.TIP_CLOSED_KEY, true)
        // The owner's tailnet known, so this app, on no tailnet of theirs, asks for no sign-in:
        // the node's screen would cover its page once loaded (NodeActionOverlay.coverNode).
        onMain {
            if (model.nodes.owner.magicDNSSuffixSeen == null) {
                model.nodes.rememberOwnerSuffix("lock-check.ts.net")
                namedTheTailnet = true
            }
        }
        scenario = ActivityScenario.launch(MainActivity::class.java)
        app = onMain { model.registry.add(URI("https://lock-check.example.invalid/")) }
        onMain { model.router.open(app) }
        waitFor("the app's page on screen") { onMain { model.pool.onScreen == app.id } }
        page = onMain { model.pool.page(app) }
        waitFor("the page's view in the window") { onMain { page.view.isAttachedToWindow } }
        onMain { page.view.loadDataWithBaseURL(app.startURL.toString(), html, "text/html", "utf-8", app.startURL.toString()) }
        waitFor("the page") { evaluate("document.title") == "\"ready\"" && onMain { page.hasLoadedOnce.value } }
        // A person touches only a page they see. Until the cover lifts it takes every touch
        // (CoverLayer), and it lifts as the screen recomposes, a frame or more after hasDrawn,
        // in the same pass that gives the page its keys back (coveredBy).
        waitFor("the page shows") { onMain { page.hasDrawn.value && page.view.isFocusable } }
    }

    @After
    fun tearDown() {
        // First, so a setUp that failed part way still leaves the shared delay as it found it.
        lockAfter?.let { model.lock.lockAfterSeconds = it }
        runBlocking { model.lock.unlock(fingerprint) }
        onMain { model.router.openApp.value = null }
        // The registry drops the app's views, which WebView takes only on the main thread.
        if (::app.isInitialized) runBlocking(Dispatchers.Main) { model.registry.remove(app.id) }
        if (::scenario.isInitialized) scenario.close()
        if (namedTheTailnet) {
            onMain { model.nodes.rememberOwnerSuffix(null) }
            // Its removal is an apply the ending test process can drop, which would leave the next
            // run's apps with no sign-in screen. The same settings, written through now.
            PreferencesStore(instrumentation.targetContext).flush()
        }
    }

    // Helpers

    private fun evaluate(script: String): String? {
        val result = ArrayBlockingQueue<String>(1)
        onMain { page.view.evaluateJavascript(script) { result.offer(it) } }
        return result.poll(5, TimeUnit.SECONDS)
    }

    /** Runs a shell command and waits for it to finish. */
    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }

    // A read that fails fails the test, so a comparison of two failed reads can't pass.
    private fun number(script: String): Double =
        evaluate(script)?.toDoubleOrNull() ?: throw AssertionError("no number from $script")

    private fun lock() {
        onMain { model.lock.lock() }
        waitFor("the page to leave the window") { onMain { !page.view.isAttachedToWindow } }
        instrumentation.waitForIdleSync()
    }

    private fun unlock() {
        runBlocking { model.lock.unlock(fingerprint) }
        waitFor("the page back in the window") { onMain { page.view.isAttachedToWindow } }
        instrumentation.waitForIdleSync()
    }

    /** Leaves Ovenlight and comes back past the delay, to the lock and the system's prompt. */
    private fun leaveAndComeBackLocked() {
        model.lock.lockAfterSeconds = 0
        scenario.moveToState(Lifecycle.State.CREATED)
        Thread.sleep(500)
        scenario.moveToState(Lifecycle.State.RESUMED)
        waitFor("the lock") { model.lock.isLocked.value }
        model.lock.lockAfterSeconds = 300
    }

    /**
     * A key, as a keyboard sends it to whatever window has focus. Through UiAutomation, since that
     * may be the system's unlock prompt, which Android 10 lets no app's own events reach.
     */
    private fun press(key: Int) {
        val down = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            instrumentation.uiAutomation.injectInputEvent(KeyEvent(down, SystemClock.uptimeMillis(), action, key, 0), true)
        }
    }

    /** Closes the system's prompt with Back, once it shows: before, Back would go to the lock screen and leave. */
    private fun closeThePrompt() {
        if (!model.lock.isAuthenticating.value) return
        waitFor("the prompt") { find("Unlock Ovenlight") != null }
        press(KeyEvent.KEYCODE_BACK)
        waitFor("the prompt to close") { !model.lock.isAuthenticating.value }
    }

    /** The text, descriptions and classes of every window on screen, as TalkBack reads them. */
    private fun screen(): List<String> {
        val ui = instrumentation.uiAutomation
        ui.serviceInfo = ui.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }
        Thread.sleep(500)
        val seen = mutableListOf<String>()
        fun walk(node: AccessibilityNodeInfo?) {
            node ?: return
            listOfNotNull(node.text, node.contentDescription, node.className).forEach { seen += it.toString() }
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        ui.windows.forEach { walk(it.root) }
        return seen
    }

    /**
     * The middle of what on screen shows or describes itself as [label], in any window but the page's.
     * [fresh]: where it is now, past UiAutomation's cache, which a move alone doesn't update.
     */
    private fun find(label: String, fresh: Boolean = false): Pair<Float, Float>? = bounds(label, fresh)?.let { it.exactCenterX() to it.exactCenterY() }

    /** Where [label] is on screen, as [find] finds it. */
    private fun bounds(label: String, fresh: Boolean = false): Rect? {
        screen()
        fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || node.className == "android.webkit.WebView") return null
            if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
            return (0 until node.childCount).firstNotNullOfOrNull { walk(node.getChild(it)) }
        }
        val node = instrumentation.uiAutomation.windows.firstNotNullOfOrNull { walk(it.root) } ?: return null
        if (fresh) node.refresh()
        return Rect().also(node::getBoundsInScreen)
    }

    /** The topmost of Ovenlight's windows. */
    private fun topWindow(): List<String> {
        screen()
        val top = instrumentation.uiAutomation.windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.maxBy { it.layer }
        val seen = mutableListOf<String>()
        fun walk(node: AccessibilityNodeInfo?) {
            node ?: return
            listOfNotNull(node.text, node.contentDescription).forEach { seen += it.toString() }
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(top.root)
        return seen
    }

    private val pageMarks = listOf("Page under the lock", "Alpha option", "Beta option", "Gamma option", "android.webkit.WebView")

    /** The middle of a page element on screen, or with [atEnd] its far end, where a date input's calendar button is. */
    private fun element(id: String, atEnd: Boolean = false): Pair<Float, Float> {
        val x = if (atEnd) "r.right - 14" else "r.left + r.width / 2"
        val box = evaluate("(r => [$x, r.top + r.height / 2])(document.getElementById('$id').getBoundingClientRect()).join(' ')")
            ?.trim('"')?.split(' ')?.map(String::toFloat) ?: error("no $id")
        return onMain {
            val at = IntArray(2).also(page.view::getLocationOnScreen)
            val scale = page.view.resources.displayMetrics.density
            (at[0] + box[0] * scale) to (at[1] + box[1] * scale)
        }
    }

    // The safe area

    /** The page's `env(safe-area-inset-top)`, in CSS pixels (dp). */
    private fun topInset(): Double {
        evaluate("document.body.insertAdjacentHTML('beforeend', \"<div id=inset style='position:fixed;padding-top:env(safe-area-inset-top)'></div>\")")
        val env = number("parseFloat(getComputedStyle(document.getElementById('inset')).paddingTop)")
        evaluate("document.getElementById('inset').remove()")
        return env
    }

    private fun viewTop(): Int = onMain { IntArray(2).also(page.view::getLocationOnScreen)[1] }

    /**
     * Switches the emulator's navigation, `gestural` or `threebutton`, and waits for the window
     * and the bar to follow. The window's insets can follow first, while the bar still takes the
     * touches at the bottom of the screen, where a tap on a field would then land on the bar.
     */
    private fun navigation(mode: String) {
        // Read to the end, so the switch has been made before the wait starts; System UI can take
        // more than 15 s to redraw its bar while the rest of the suite loads the emulator.
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("cmd overlay enable-exclusive --category com.android.internal.systemui.navbar.$mode"),
        ).use { it.readBytes() }
        val buttons = mode == "threebutton"
        waitFor("$mode navigation", millis = 30_000) { (tappableBottom() > 0) == buttons && (buttons || !barTakesTouches()) }
        instrumentation.waitForIdleSync()
    }

    private fun tappableBottom(): Int = onMain { ViewCompat.getRootWindowInsets(page.view)?.getInsets(WindowInsetsCompat.Type.tappableElement())?.bottom ?: 0 }

    /**
     * Whether the navigation bar's window takes touches, as input sees it: System UI's bar on
     * Android 10, the launcher's taskbar on later phones. Behind the gesture handle it takes none.
     */
    private fun barTakesTouches(): Boolean {
        val bar = String(shell("dumpsys input")).lines()
            .firstOrNull { ("NavigationBar0" in it || " Taskbar," in it) && "touchableRegion=" in it } ?: return false
        return !bar.substringAfter("touchableRegion=").startsWith("<empty>")
    }

    /** How far the page's view stops short of the bottom of the screen, in pixels. */
    private fun viewGap(): Int = onMain {
        val at = IntArray(2).also(page.view::getLocationOnScreen)
        page.view.rootView.height - (at[1] + page.view.height)
    }

    /**
     * A tapped notification for another app waits while the open app's Send feedback holds a
     * note, as a link does, and opens once the sheet closes: opening it at once would close the
     * app, and the note with it.
     */
    @Test
    fun testANotificationWaitsForUnsentFeedback() {
        val other = onMain { model.registry.add(URI("https://feedback-check.example.invalid/")) }
        try {
            // The app's key, made as its first registration makes it, seals what its connector would send.
            val key = Json.parseToJsonElement(model.push.due(other)!!.first).jsonObject.getValue("key").jsonPrimitive.content
            val message = """{"v":1,"kind":"app","id":"feedback-check","at":${Instant.now().epochSecond},"host":"${other.host}","title":"Bins tonight","path":"/"}"""
            val sealed = Sealing.GoCore.sealPush(Base64.getDecoder().decode(key), message.toByteArray())
            val draft = onMain { FeedbackDraft(screenshot = null, pageURL = null).apply { note.setTextAndPlaceCursorAtEnd("The list stops scrolling.") } }
            onMain {
                page.feedback.value = draft
                model.openNotification(sealed, null)
            }
            Thread.sleep(2_000)
            assertEquals("the app with the note stays open", app.id, onMain { model.router.openApp.value?.id })
            assertSame(draft, onMain { page.feedback.value })
            onMain { page.feedback.value = null }
            waitFor("the notification's app") { onMain { model.router.openApp.value?.id } == other.id }
        } finally {
            runBlocking(Dispatchers.Main) { model.registry.remove(other.id) }
        }
    }

    /** A page's second alert shows once the person answers its first, though the first one's window may still be going. */
    @Test
    fun testAPagesSecondAlertFollowsTheFirst() {
        evaluate("setTimeout(() => { alert('First alert'); alert('Second alert'); window.alerted = true })")
        waitFor("the first alert") { find("First alert") != null }
        tap(find("OK")!!)
        waitFor("the second alert") { find("Second alert") != null }
        tap(find("OK")!!)
        waitFor("the page going on") { evaluate("window.alerted") == "true" }
    }

    /** Under Ovenlight's own feedback sheet, a page's alert is answered at once and never shows. */
    @Test
    fun testAPagesAlertWaitsOutTheFeedbackSheet() {
        val draft = onMain { FeedbackDraft(screenshot = null, pageURL = null) }
        try {
            onMain { page.feedback.value = draft }
            waitFor("the feedback sheet") { onMain { OvenlightCovers.up } }
            evaluate("setTimeout(() => { alert('Under the sheet'); window.alerted = true })")
            waitFor("the page going on") { evaluate("window.alerted") == "true" }
            assertNull(find("Under the sheet"))
        } finally {
            onMain { page.feedback.value = null }
        }
    }

    /**
     * Downloads keep coming while the first one's sheet shows, since that sheet answers the page
     * and isn't one of Ovenlight's own covers. The app's removal in [tearDown] takes the files.
     */
    @Test
    fun testDownloadsKeepComingWhileTheFirstSheetShows() {
        fun download(n: Int) = onMain {
            page.downloads.clicked("data:text/plain,$n", "$n.txt")
            page.downloads.onDownloadStart("data:text/plain,$n", "agent", null, "text/plain", 0)
        }
        download(1)
        waitFor("the first file's sheet") { find("1.txt") != null && find("Save") != null }
        assertFalse("the page's own download sheet counts as Ovenlight's", onMain { OvenlightCovers.up })
        download(2)
        download(3)
        waitFor("the files after the first") { onMain { DownloadShelf.waiting.value[app.id].orEmpty().size } == 3 }
    }

    /** An open page's text follows the phone's font size, as in Chrome. */
    @Test
    fun testAPagesTextFollowsTheFontSize() {
        evaluate("document.body.insertAdjacentHTML('beforeend', \"<span id=sample style='font-size:16px'>Sample text</span>\")")
        val height = { number("document.getElementById('sample').getBoundingClientRect().height") }
        val normal = height()
        try {
            shell("settings put system font_scale 2.0")
            waitFor("the text at twice the size") { height() > normal * 1.5 }
        } finally {
            shell("settings put system font_scale 1.0")
        }
        waitFor("the text back to its size") { height() == normal }
    }

    /** A page's `100vh` is as tall as the view it shows in, not 0. */
    @Test
    fun testAPagesViewportHeightIsTheViews() {
        evaluate("document.body.insertAdjacentHTML('beforeend', \"<div id=full style='height:100vh'></div>\")")
        val full = number("document.getElementById('full').getBoundingClientRect().height")
        val view = onMain { page.view.height / page.view.resources.displayMetrics.density.toDouble() }
        assertTrue("100vh is $full", full > 0)
        assertEquals("100vh against the view's height", view, full, 1.0)
    }

    /**
     * Every page starts below the band Ovenlight keeps at the top, the status bar's height and the
     * handle's, and sees no top inset, whether it asks for `viewport-fit=cover` or not, however it
     * came on screen: opened, reopened from the pool, after the lock, on its side and back. It stays
     * put behind its own full screen, which hides the status bar. At the bottom a page that doesn't
     * cover the screen runs under the gesture handle, as on iOS, and stops above three-button
     * navigation.
     */
    @Test
    fun testEveryPageStartsBelowTheStatusBarAndTheHandle() {
        val density = onMain { page.view.resources.displayMetrics.density }
        fun assertBelowTheBand(how: String) {
            val below = onMain {
                val insets = ViewCompat.getRootWindowInsets(page.view) ?: error("no insets")
                val top = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()).top.toFloat()
                val statusBar = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars()).top.toFloat()
                top + chromeBandHeight(top, statusBar, insets.getInsets(WindowInsetsCompat.Type.displayCutout()).top.toFloat(), density)
            }
            waitFor("the page below the band, $how") { kotlin.math.abs(viewTop() - below) < density }
            assertEquals("$how: env(safe-area-inset-top)", 0.0, topInset(), 0.0)
        }
        onMain { page.view.loadDataWithBaseURL(app.startURL.toString(), html.replace("initial-scale=1", "initial-scale=1, viewport-fit=cover"), "text/html", "utf-8", null) }
        waitFor("the cover page") { onMain { page.look.value.cover } }
        assertBelowTheBand("a cover page, opened")

        onMain { model.router.openApp.value = null }
        waitFor("the page to leave the window") { onMain { !page.view.isAttachedToWindow } }
        onMain { model.router.open(app) }
        waitFor("the page back in the window") { onMain { page.view.isAttachedToWindow } }
        assertBelowTheBand("reopened")

        lock()
        unlock()
        assertBelowTheBand("unlocked")

        // The display turned, as a person turns the phone: Android 16 ignores an app's requested
        // orientation on a tablet.
        val wide = { onMain { page.view.width > page.view.height } }
        val upright = wide()
        try {
            shell("settings put system accelerometer_rotation 0")
            shell("settings put system user_rotation 1")
            waitFor("on its side") { wide() != upright }
            assertBelowTheBand("on its side")
        } finally {
            shell("settings put system user_rotation 0")
        }
        waitFor("upright again") { wide() == upright }
        assertBelowTheBand("rotated and back")

        evaluate("document.body.insertAdjacentHTML('beforeend', \"<button id=full style='position:fixed;left:0;top:45%;width:100%;height:96px' onclick='document.documentElement.requestFullscreen()'>Full</button>\")")
        val top = viewTop()
        tap(element("full"))
        waitFor("full screen") { onMain { page.edges.fullscreen.value != null } }
        instrumentation.waitForIdleSync()
        Thread.sleep(1_000)
        assertEquals("the page behind full screen stays where it was", top, viewTop())
        onMain { page.edges.exitFullscreen() }
        waitFor("full screen to end") { onMain { page.edges.fullscreen.value == null } }
        assertBelowTheBand("after full screen")

        onMain { page.view.loadDataWithBaseURL(app.startURL.toString(), html, "text/html", "utf-8", null) }
        waitFor("the plain page") { onMain { !page.look.value.cover } }
        assertBelowTheBand("a plain page")
        val wasGestural = Settings.Secure.getInt(instrumentation.targetContext.contentResolver, "navigation_mode", 0) == 2
        try {
            navigation("gestural")
            waitFor("the plain page under the gesture handle") { viewGap() == 0 }
            navigation("threebutton")
            waitFor("the plain page above the buttons") { viewGap() == tappableBottom() }
        } finally {
            navigation(if (wasGestural) "gestural" else "threebutton")
        }
    }

    /**
     * The status bar icons read on the band: light ones on a dark header in light mode, and
     * through a switch to dark mode and back on a page with no header color of its own, which
     * leaves the band the phone's background. From Android 11, the first whose
     * `cmd uimode night` switches the mode.
     */
    @Test
    @SdkSuppress(minSdkVersion = 30)
    fun testTheStatusBarIconsFollowTheBand() {
        lateinit var window: Window
        scenario.onActivity { window = it.window }
        val darkIcons = { onMain { WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars } }
        val load = { head: String -> onMain { page.view.loadDataWithBaseURL(app.startURL.toString(), html.replace("<title>", "$head<title>"), "text/html", "utf-8", null) } }
        load("<meta name=theme-color content='#1e3fa8'>")
        waitFor("light icons on a dark header in light mode") { !darkIcons() }
        load("<meta name=color-scheme content='light dark'>")
        waitFor("dark icons on the phone's background") { darkIcons() }
        val shell = { command: String -> instrumentation.uiAutomation.executeShellCommand(command).close() }
        try {
            for (night in listOf(true, false)) {
                shell("cmd uimode night ${if (night) "yes" else "no"}")
                waitFor("night mode $night") { onMain { window.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES } == night }
                waitFor("dark icons with night mode $night") { darkIcons() == !night }
            }
        } finally {
            shell("cmd uimode night no")
        }
    }

    /**
     * Android only: the band is what the page paints at its top, though `html` and `body` have no
     * background, as a page dark only on a full-height element inside is. A page that paints
     * nothing there has its canvas: WebView's white, or Chromium's dark one under a dark color scheme.
     * Below Android 13 the window is secure, which blanks a screenshot, so it isn't while the test
     * reads the screen, and is again after. Below Android 11 only the rows in light mode run, since
     * `cmd uimode night` switches the mode only from there (see [testTheStatusBarIconsFollowTheBand]).
     */
    @Test
    fun testTheBandIsWhatThePagePaintsAtTheTop() {
        lateinit var window: Window
        scenario.onActivity { window = it.window }
        val bare = "<!doctype html><meta name=viewport content='width=device-width, initial-scale=1'><title>top</title><body style='margin:0'><p style='margin:240px 0 0'>A page"
        val rootDiv = "<!doctype html><meta name=viewport content='width=device-width, initial-scale=1'><title>top</title><body style='margin:0'><div style='min-height:100vh;background:#1c1f26;color:#eee'><p style='margin:0;padding-top:240px'>A page</div>"
        val load = { html: String -> onMain { page.view.loadDataWithBaseURL(app.startURL.toString(), html, "text/html", "utf-8", null) } }
        fun night(on: Boolean) {
            shell("cmd uimode night ${if (on) "yes" else "no"}")
            waitFor("night mode $on") { onMain { window.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES } == on }
        }
        val secure = onMain { window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 }
        try {
            if (secure) onMain { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
            for ((on, html, color) in listOf(
                Triple(false, bare, 0xffffffff.toInt()),
                Triple(true, bare, 0xffffffff.toInt()),
                Triple(true, bare.replace("<title>", "<meta name=color-scheme content='light dark'><title>"), 0xff121212.toInt()),
                Triple(false, bare.replace("<title>", "<meta name=color-scheme content='light dark'><title>"), 0xffffffff.toInt()),
                Triple(false, bare.replace("<title>", "<style>:root{color-scheme:dark}</style><title>"), 0xff121212.toInt()),
                Triple(true, rootDiv, 0xff1c1f26.toInt()),
                Triple(false, rootDiv, 0xff1c1f26.toInt()),
            )) {
                if (on && Build.VERSION.SDK_INT < 30) continue
                night(on)
                load(html)
                val top = viewTop()
                // At the left edge, clear of the handle's mark.
                var last = "no screenshot"
                try {
                    waitFor("the band the page's top, night mode $on, ${html.substringBefore("<title>").substringAfter("initial-scale=1'>").ifEmpty { "no CSS" }}") {
                        val shot = instrumentation.uiAutomation.takeScreenshot() ?: return@waitFor false
                        val band = shot.getPixel(4, top - 2)
                        val row = shot.getPixel(4, top + 1)
                        last = "band ${Integer.toHexString(band)}, page ${Integer.toHexString(row)}"
                        band == row && row == color
                    }
                } catch (e: AssertionError) {
                    throw AssertionError("${e.message}: $last")
                }
            }
        } finally {
            if (secure) onMain { window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
            shell("cmd uimode night no")
        }
    }

    /**
     * Android only: three-button navigation's icons read on the page behind them, as the status
     * bar's do on the band: light ones on a dark page in light mode, dark ones on a white page in
     * dark mode.
     */
    @Test
    @SdkSuppress(minSdkVersion = 30)
    fun testTheNavigationButtonsFollowThePage() {
        lateinit var window: Window
        scenario.onActivity { window = it.window }
        val darkButtons = { onMain { WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightNavigationBars } }
        val load = { color: String ->
            onMain { page.view.loadDataWithBaseURL(app.startURL.toString(), html.replace("<title>", "<style>html{background:$color}</style><title>"), "text/html", "utf-8", null) }
        }
        load("#1e3fa8")
        waitFor("light buttons on a dark page in light mode") { !darkButtons() }
        try {
            shell("cmd uimode night yes")
            waitFor("night mode") { onMain { window.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES } }
            load("#ffffff")
            waitFor("dark buttons on a white page in dark mode") { darkButtons() }
        } finally {
            shell("cmd uimode night no")
        }
    }

    // The lock

    /** The launcher under an open app takes none of its touches, and TalkBack doesn't reach it. */
    @Test
    fun testTheLauncherUnderAnOpenAppIsOutOfReach() {
        // The launcher's Lock sits at the top start, partly under the app's band below the status bar.
        val (width, density, statusBar) = onMain {
            Triple(page.view.rootView.width, page.view.resources.displayMetrics.density, ViewCompat.getRootWindowInsets(page.view)?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0)
        }
        val band = statusBar + 12 * density
        // The handle, which takes the whole band while the pill is tucked, brings the pill back, leaving the band's sides bare.
        tap(width / 2f to band)
        instrumentation.waitForIdleSync()
        Thread.sleep(500)
        tap(28 * density to band)
        instrumentation.waitForIdleSync()
        Thread.sleep(500)
        assertFalse("a tap at the app's top corner locked Ovenlight", model.lock.isLocked.value)
        val seen = screen()
        for (mark in listOf("Lock Ovenlight", "More")) assertFalse("the launcher's $mark under the app: $seen", seen.contains(mark))
    }

    /**
     * A finger pressed for 50 ms at [from], then drawn [by] pixels down over [millis] in real time,
     * as WebView takes its moves. Each move carries the time it stands for, never ahead of the
     * clock, since delivering one can take longer than the gap between them. [before] runs before
     * it lifts, at once after its last move, and it lifts even if [before] fails, so no touch stays
     * down for the next test.
     */
    private fun pullDown(from: Pair<Float, Float>, by: Float, millis: Long, before: () -> Unit = {}) {
        val (x, y) = from
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, dy: Float, at: Long) = instrumentation.sendPointerSync(MotionEvent.obtain(down, at, action, x, y + dy, 0))
        send(MotionEvent.ACTION_DOWN, 0f, down)
        Thread.sleep(50)
        val steps = maxOf(1, (millis / 16).toInt())
        var at = down + 50
        for (step in 1..steps) {
            Thread.sleep(millis / steps)
            at += millis / steps
            send(MotionEvent.ACTION_MOVE, by * step / steps, at)
        }
        val held = SystemClock.uptimeMillis()
        try {
            before()
        } finally {
            send(MotionEvent.ACTION_UP, by, at + SystemClock.uptimeMillis() - held)
        }
    }

    /** Home, and the page gone from the window, so the app opens again afresh, its pill tucked away, rather than coming back mid close. */
    private fun goneHome() {
        waitFor("the launcher") { onMain { model.router.openApp.value == null } }
        waitFor("the page to leave the window") { onMain { !page.view.isAttachedToWindow } }
    }

    private fun reopen() {
        onMain { model.router.open(app) }
        waitFor("the app's page on screen") { onMain { model.pool.onScreen == app.id } }
        waitFor("the handle") { find("Show app menu") != null }
    }

    /**
     * A pull down that starts in the page only brings the pill back. One on All Apps or on the
     * handle goes home, slow or flicked, the app following the finger down on its way.
     */
    @Test
    fun testThePageKeepsItsPullsAndTheChromeGoesHome() {
        val density = onMain { page.view.resources.displayMetrics.density }
        // A page that scrolls, as WebView reports a pull past the top only of one that does.
        evaluate("document.body.insertAdjacentHTML('beforeend', \"<div style='height:5000px'></div>\")")
        val (width, height) = onMain { page.view.rootView.width to page.view.rootView.height }
        pullDown(width / 2f to height / 3f, by = 200 * density, millis = 800)
        waitFor("the pill") { find("All apps") != null }
        assertSame(app, onMain { model.router.openApp.value })
        pullDown(find("All apps")!!, by = 400 * density, millis = 1_000)
        goneHome()

        reopen()
        tap(find("Show app menu")!!)
        waitFor("the pill") { find("All apps") != null }
        // Below the page's fields and its choice.
        tap(width / 2f to height * 0.9f)
        waitFor("the pill tucked away") { find("Show app menu") != null && find("All apps") == null }
        // The pull starts on the mark, in the middle of the band's foot, which sits 8 dp or more
        // below where the system's own swipe from the top ends, as the window's insets give it.
        fun mark() = bounds("Show app menu")!!.let { it.exactCenterX() to it.bottom - ChromeHandleHeight.value / 2 * density }
        val swipesEnd = onMain {
            val insets = ViewCompat.getRootWindowInsets(page.view) ?: error("no insets")
            maxOf(insets.getInsets(WindowInsetsCompat.Type.statusBars()).top, insets.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures()).top)
        }
        assertTrue("the mark at ${mark().second}, the system's swipe to $swipesEnd", mark().second >= swipesEnd + 8 * density - 1)
        // A swipe from the status bar is the system's: it pulls down the shade, and the app stays.
        shell("input swipe ${width / 2} ${swipesEnd / 2} ${width / 2} ${swipesEnd / 2 + (400 * density).toInt()} 1000")
        Thread.sleep(1_500)
        shell("cmd statusbar collapse")
        assertSame("a swipe from the status bar left the app", app, onMain { model.router.openApp.value })
        waitFor("the handle after the shade") { find("Show app menu") != null }
        // The app follows the finger, unless Remove animations is on. It opens again with
        // animations off, so the handle is found where it ends up, not mid zoom.
        val scale = Settings.Global.getString(instrumentation.targetContext.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE) ?: "1"
        fun animations(scale: String) {
            shell("settings put global animator_duration_scale $scale")
            waitFor("animations at $scale") { onMain { ValueAnimator.areAnimatorsEnabled() == (scale.toFloat() > 0) } }
        }
        try {
            for (follows in listOf(false, true)) {
                animations(if (follows) "1" else "0")
                val handle = find("Show app menu")!!
                pullDown(mark(), by = 400 * density, millis = 1_000) {
                    val moved = (find("Show app menu", fresh = true)?.second ?: 0f) - handle.second
                    assertEquals("the handle moved $moved px", follows, moved > 300 * density)
                }
                goneHome()
                animations("0")
                reopen()
            }
        } finally {
            animations(scale)
        }

        // A flick, 60 dp at 1200 dp a second, goes the rest of the way.
        pullDown(mark(), by = 60 * density, millis = 50)
        goneHome()
    }

    @Test
    fun testNothingOfThePageIsInTheAccessibilityTreeUnderTheLock() {
        // WebView builds its tree once an accessibility service first asks.
        waitFor("the page in the accessibility tree") { screen().contains("Page under the lock") }
        lock()
        val locked = screen()
        for (mark in pageMarks) assertFalse("$mark under the lock: $locked", locked.contains(mark))
        assertTrue("the lock screen shows: $locked", locked.any { it.contains("Ovenlight is locked") || it.contains("Unlock") })
    }

    /** Android only: an open app's pill takes a new name as soon as it's renamed. */
    @Test
    fun testAnOpenAppTakesItsNewName() {
        onMain { model.registry.rename(app.id, "Renamed Check") }
        waitFor("the handle") { find("Show app menu") != null }
        tap(find("Show app menu")!!)
        waitFor("the pill, renamed") { find("Renamed Check options") != null }
    }

    /** Android only: a keyboard scrolls the page as soon as it opens, with no tap on it first. */
    @Test
    fun testAKeyboardReachesThePageAsItOpens() {
        evaluate("document.body.insertAdjacentHTML('beforeend', \"<div style='height:5000px'></div>\")")
        press(KeyEvent.KEYCODE_PAGE_DOWN)
        waitFor("the page scrolled") { number("window.scrollY") > 0 }
    }

    // The soft keyboard and the bottom safe area

    /** The open app's window insets of [type], in pixels. */
    private fun inset(type: Int) = onMain { ViewCompat.getRootWindowInsets(page.view)?.getInsets(type) ?: error("no insets") }

    /**
     * A page with a composer fixed to its bottom, as a chat's is, padded by the bottom safe area,
     * and a field in the page's flow about 200 px above where the page's bottom starts.
     */
    private fun loadComposerPage(cover: Boolean) {
        val fit = if (cover) ", viewport-fit=cover" else ""
        // Numbered, so the wait below can't pass on the composer page this one replaces.
        val title = "composer ${++composerLoads}"
        val composer = """
            <!doctype html><meta name=viewport content='width=device-width, initial-scale=1$fit'>
            <title>$title</title><body style='margin:0'><div style='height:calc(100vh - 248px)'>Messages</div>
            <input id=inflow aria-label='Field' style='display:block;width:100%;height:48px;box-sizing:border-box;font-size:20px'>
            <div style='height:3000px'></div>
            <div id=bar style='position:fixed;left:0;right:0;bottom:0;padding-bottom:env(safe-area-inset-bottom)'>
              <input id=composer aria-label='Composer' style='display:block;width:100%;height:48px;box-sizing:border-box;font-size:20px'>
            </div>
        """.trimIndent()
        onMain { page.view.loadDataWithBaseURL(app.startURL.toString(), composer, "text/html", "utf-8", null) }
        waitFor("the composer page") {
            evaluate("document.readyState == 'complete' && document.title") == "\"$title\"" && onMain { page.look.value.cover == cover }
        }
        waitForAFrame(page.view)
    }

    /**
     * Lets the soft keyboard show on the emulator, which has a hardware keyboard, and restores the
     * setting after [block]. [animated] also puts the three animation scales at 1 for [block], as a
     * phone has them, so the keyboard slides and the page follows it: the emulators run with them at
     * 0 (avds.sh), where both move in one step and a test of the keyboard tells nothing of a phone.
     */
    private fun withSoftKeyboard(animated: Boolean = false, block: () -> Unit) {
        val was = String(shell("settings get secure show_ime_with_hard_keyboard")).trim()
        val scales = if (animated) listOf(Settings.Global.WINDOW_ANIMATION_SCALE, Settings.Global.TRANSITION_ANIMATION_SCALE, Settings.Global.ANIMATOR_DURATION_SCALE) else emptyList()
        val scalesWere = scales.associateWith { Settings.Global.getString(instrumentation.targetContext.contentResolver, it) }
        shell("settings put secure show_ime_with_hard_keyboard 1")
        try {
            for (scale in scales) shell("settings put global $scale 1")
            if (animated) waitFor("animations on") { onMain { ValueAnimator.areAnimatorsEnabled() } }
            block()
        } finally {
            shell(if (was == "null" || was.isEmpty()) "settings delete secure show_ime_with_hard_keyboard" else "settings put secure show_ime_with_hard_keyboard $was")
            for ((scale, value) in scalesWere) shell(if (value == null) "settings delete global $scale" else "settings put global $scale $value")
            val animatorsWere = (scalesWere[Settings.Global.ANIMATOR_DURATION_SCALE] ?: "1").toFloat() > 0
            if (animated) waitFor("animations as they were") { onMain { ValueAnimator.areAnimatorsEnabled() == animatorsWere } }
        }
    }

    /**
     * Android only: the soft keyboard never covers the field it types into. A composer fixed to
     * the bottom of a page, and a field in its flow low on the screen, once tapped, show above the
     * keyboard, and the part of the page a person sees (the visual viewport) ends where the
     * keyboard starts: on a page that covers the screen and one that doesn't, behind the gesture
     * handle and three-button navigation, with the keyboard sliding as on a phone.
     */
    @Test
    fun testTheKeyboardKeepsTheFocusedFieldInView() {
        lateinit var window: Window
        scenario.onActivity { window = it.window }
        val density = onMain { page.view.resources.displayMetrics.density }
        val ime = WindowInsetsCompat.Type.ime()
        // innerHeight, the visual viewport's height, offset and scale, and the field's top and
        // bottom, in CSS pixels; then the view's top and the keyboard's, in screen pixels.
        fun state(field: String): List<Double> {
            val seen = evaluate(
                "(r => [innerHeight, visualViewport.height, visualViewport.offsetTop, visualViewport.scale, r.top, r.bottom])" +
                    "(document.getElementById('$field').getBoundingClientRect()).join(' ')",
            )?.trim('"')?.split(' ')?.map(String::toDouble) ?: error("no page state")
            val keyboardTop = onMain { page.view.rootView.height } - inset(ime).bottom
            return seen + viewTop().toDouble() + keyboardTop.toDouble()
        }
        val wasGestural = Settings.Secure.getInt(instrumentation.targetContext.contentResolver, "navigation_mode", 0) == 2
        // Every case runs and each miss is named, so one run shows which the keyboard covers.
        val misses = mutableListOf<String>()
        withSoftKeyboard(animated = true) {
            try {
                for (mode in listOf("gestural", "threebutton")) for (cover in listOf(true, false)) for (field in listOf("composer", "inflow")) {
                    // A cover page's bottom safe area is 0 in WebView on Android 10.
                    if (cover && Build.VERSION.SDK_INT < 30) continue
                    val how = "the $field, ${if (cover) "a cover page" else "a plain page"}, $mode navigation"
                    navigation(mode)
                    loadComposerPage(cover)
                    val innerBefore = number("innerHeight")
                    tap(element(field))
                    waitFor("the field focused, $how") { evaluate("document.activeElement.id") == "\"$field\"" }
                    onMain { WindowCompat.getInsetsController(window, page.view).show(ime) }
                    waitFor("the keyboard, $how", millis = 30_000) { inset(ime).bottom > 0 }
                    // Settled: the same twice, half a second apart, past the keyboard's animation and WebView's 200 ms throttle.
                    var last = emptyList<Double>()
                    waitFor("the page to settle, $how") {
                        Thread.sleep(400)
                        val now = state(field)
                        (now == last).also { last = now }
                    }
                    val inner = last[0]
                    val seen = last[1]
                    val offset = last[2]
                    val px = density * last[3]
                    val top = last[4]
                    val bottom = last[5]
                    val viewAt = last[6]
                    val keyboardTop = last[7]
                    val facts = "$how: innerHeight $innerBefore then $inner, visualViewport $seen tall at offset $offset, " +
                        "field $top to $bottom, view at $viewAt px, keyboard at $keyboardTop px, density $density"
                    if (bottom > inner + 1) misses += "the field below the layout viewport: $facts"
                    if (top < offset - 1) misses += "the field above the visual viewport: $facts"
                    if (viewAt + (bottom - offset) * px > keyboardTop + 2) misses += "the field under the keyboard: $facts"
                    if (viewAt + seen * px > keyboardTop + 2) misses += "the visual viewport runs under the keyboard: $facts"
                    if (viewAt + seen * px < keyboardTop - 2) misses += "the visual viewport stops short of the keyboard: $facts"
                    onMain { WindowCompat.getInsetsController(window, page.view).hide(ime) }
                    waitFor("the keyboard gone, $how", millis = 30_000) { inset(ime).bottom == 0 }
                    evaluate("document.activeElement.blur()")
                }
            } finally {
                navigation(if (wasGestural) "gestural" else "threebutton")
            }
        }
        assertTrue(misses.joinToString("\n"), misses.isEmpty())
    }

    /** Loads [html] into the app's page and waits for it, by its [title]. */
    private fun loadPage(html: String, title: String) {
        // The page before may be this one: a mark on its window tells it from the new document's.
        evaluate("window.left = true")
        onMain { page.view.loadDataWithBaseURL(app.startURL.toString(), html, "text/html", "utf-8", null) }
        waitFor("the $title page") { evaluate("!window.left && document.readyState == 'complete' && document.title") == "\"$title\"" }
        waitForAFrame(page.view)
    }

    /** A page as tall as the screen at load and no taller, so its field ends at its bottom. */
    private val bottomPage = """
        <!doctype html><meta name=viewport content='width=device-width, initial-scale=1'>
        <title>bottom field</title><body style='margin:0'><div id=notes>Notes</div>
        <input id=field aria-label='Bottom field' style='display:block;width:100%;height:40px;box-sizing:border-box;margin:0;font-size:16px'>
        <script>document.getElementById('notes').style.height = (innerHeight - 40) + 'px';</script>
    """.trimIndent()

    /** An ordinary page, with a field whose bottom is 600 CSS px down and more page below it. */
    private val lowFieldPage = """
        <!doctype html><meta name=viewport content='width=device-width, initial-scale=1'>
        <title>low field</title><body style='margin:0'><div style='height:552px'>Notes</div>
        <input id=field aria-label='Low field' style='display:block;width:100%;height:48px;box-sizing:border-box;margin:0;font-size:20px'>
        <div style='height:1500px'></div>
    """.trimIndent()

    /**
     * Android only: the page sees one viewport as the keyboard comes and goes. In every frame of a
     * show and a hide, its layout (innerHeight) and the part a person sees (the visual viewport)
     * are the same height: the view resizes for the keyboard, and WebView isn't also handed the
     * keyboard to cut its visual viewport by, or Chromium's one scroll to the field may center it
     * in a viewport that lasts a frame, and the page jumps or carries the field off its top. Then a
     * field in a page laid out by its height stays where it is, and one low in an ordinary page or
     * at a page's very bottom comes up into view, behind the gesture handle and three-button
     * navigation, with the keyboard sliding as on a phone: the page makes room once, as the slide
     * ends, so Chromium's one scroll to the field is spent on the room the keyboard leaves. Where
     * Chromium makes none, as for a tap just after a load, the guard brings the field up, so the page
     * is read once the guard's time is up.
     */
    @Test
    fun testThePageSeesOneViewportAsTheKeyboardMoves() {
        lateinit var window: Window
        scenario.onActivity { window = it.window }
        val ime = WindowInsetsCompat.Type.ime()
        val webView = WebViewCompat.getCurrentWebViewPackage(instrumentation.targetContext)?.versionName
        Log.i("OvenlightTest", "WebView $webView")
        val pages = listOf(
            Triple("a page laid out by its height", "inflow") { loadComposerPage(cover = false) },
            Triple("an ordinary page", "field") { loadPage(lowFieldPage, "low field") },
            Triple("a page's bottom edge", "field") { loadPage(bottomPage, "bottom field") },
        )
        // Every frame and resize where the two heights part by a CSS pixel or more, until read.
        val watch = "(() => { window.twoViewports = []; const look = () => { if (Math.abs(innerHeight - visualViewport.height) >= 1) " +
            "twoViewports.push(innerHeight + ' and ' + visualViewport.height.toFixed(2)); }; " +
            "const frame = () => { look(); requestAnimationFrame(frame); }; frame(); " +
            "visualViewport.addEventListener('resize', look); addEventListener('resize', look); return true; })()"
        // The visual viewport's offset and height, scrollY, and the field's top and bottom, in CSS pixels.
        fun state(field: String) = evaluate(
            "(r => [visualViewport.offsetTop, visualViewport.height, scrollY, r.top, r.bottom])(document.getElementById('$field').getBoundingClientRect()).join(' ')",
        )?.trim('"')?.split(' ')?.map(String::toDouble) ?: error("no page state")
        val wasGestural = Settings.Secure.getInt(instrumentation.targetContext.contentResolver, "navigation_mode", 0) == 2
        val misses = mutableListOf<String>()
        withSoftKeyboard(animated = true) {
            try {
                for (mode in listOf("gestural", "threebutton")) for ((name, field, open) in pages) {
                    val how = "$name, $mode navigation, WebView $webView"
                    navigation(mode)
                    open()
                    val full = onMain { page.view.height }
                    assertEquals("true", evaluate(watch))
                    tap(element(field))
                    waitFor("the field focused, $how") { evaluate("document.activeElement.id") == "\"$field\"" }
                    onMain { WindowCompat.getInsetsController(window, page.view).show(ime) }
                    waitFor("the keyboard, $how", millis = 30_000) { inset(ime).bottom > 0 }
                    waitOutTheGuard()
                    // Settled: the same twice, 400 ms apart, past the keyboard's slide and Chromium's 200 ms scroll.
                    var last = emptyList<Double>()
                    waitFor("the page to settle, $how") {
                        Thread.sleep(400)
                        val now = state(field)
                        (now == last).also { last = now }
                    }
                    val (offset, seen, scrolled, top, bottom) = last
                    val facts = "$how: field $top to $bottom, visual viewport $seen tall at $offset, scrollY $scrolled"
                    if (top < offset - 1 || bottom > offset + seen + 1) misses += "the field out of view: $facts"
                    if (field == "inflow" && scrolled > 1) misses += "the page scrolled a field already in view: $facts"
                    onMain { WindowCompat.getInsetsController(window, page.view).hide(ime) }
                    waitFor("the keyboard gone, $how", millis = 30_000) { inset(ime).bottom == 0 && onMain { page.view.height } == full }
                    Thread.sleep(400)
                    val parted = evaluate("twoViewports.length + (twoViewports.length ? ': ' + twoViewports.slice(0, 4).join(', ') : '')")
                    if (parted != "\"0\"") misses += "two viewports in $parted frames or resizes: $how"
                    evaluate("document.activeElement.blur()")
                }
            } finally {
                navigation(if (wasGestural) "gestural" else "threebutton")
            }
        }
        assertTrue(misses.joinToString("\n"), misses.isEmpty())
    }

    /**
     * A back swipe from the left edge at 35% of the screen's height, drawn slowly out to 35% of its
     * width and back to 1%, then let go there, so the system's back is called off. Whether [during]
     * held at some moment with the finger out, which it waits for up to 1.5 s. [each] runs at every
     * step of the finger and for half a second after it lets go.
     */
    private fun backSwipeLetGo(each: () -> Unit, during: () -> Boolean): Boolean {
        val (width, height) = onMain { page.view.rootView.width.toFloat() to page.view.rootView.height.toFloat() }
        val y = height * 0.35f
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, x: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            instrumentation.uiAutomation.injectInputEvent(event, true)
            event.recycle()
        }
        fun draw(from: Float, to: Float) {
            for (step in 1..40) {
                Thread.sleep(16)
                send(MotionEvent.ACTION_MOVE, from + (to - from) * step / 40)
                each()
            }
        }
        var held = false
        send(MotionEvent.ACTION_DOWN, 1f)
        try {
            draw(1f, width * 0.35f)
            val until = SystemClock.uptimeMillis() + 1_500
            while (!held && SystemClock.uptimeMillis() < until) {
                held = during()
                each()
                if (!held) Thread.sleep(20)
            }
            draw(width * 0.35f, width * 0.01f)
        } finally {
            send(MotionEvent.ACTION_UP, width * 0.01f)
        }
        val after = SystemClock.uptimeMillis() + 500
        while (SystemClock.uptimeMillis() < after) {
            each()
            Thread.sleep(16)
        }
        return held
    }

    /**
     * The keyboard's top on screen as it moves, from the window's insets animation: the root's
     * insets say only where a move will end, as a back swipe's hidden while the keyboard is still up.
     */
    private inner class KeyboardAsItMoves : AutoCloseable {
        private val ime = WindowInsetsCompat.Type.ime()
        private val decor: View = onMain { page.view.rootView }
        // Main thread only.
        private var moving = false
        private var inset = 0

        init {
            onMain {
                ViewCompat.setWindowInsetsAnimationCallback(
                    decor,
                    object : WindowInsetsAnimationCompat.Callback(WindowInsetsAnimationCompat.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                        override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                            if (animation.typeMask and ime == 0) return
                            inset = ViewCompat.getRootWindowInsets(decor)?.getInsets(ime)?.bottom ?: 0
                            moving = true
                        }

                        override fun onProgress(insets: WindowInsetsCompat, running: List<WindowInsetsAnimationCompat>): WindowInsetsCompat {
                            if (running.any { it.typeMask and ime != 0 }) inset = insets.getInsets(ime).bottom
                            return insets
                        }

                        override fun onEnd(animation: WindowInsetsAnimationCompat) {
                            if (animation.typeMask and ime != 0) moving = false
                        }
                    },
                )
            }
        }

        private fun now() = onMain { if (moving) inset else ViewCompat.getRootWindowInsets(decor)?.getInsets(ime)?.bottom ?: 0 }

        /**
         * How far the field's bottom is below the keyboard's top, in screen pixels: above it at 0 or
         * less. The page answers a frame or two after the keyboard is read, so the keyboard counts
         * at the lower of its readings either side.
         */
        fun fieldBelow(): Double {
            val density = onMain { page.view.resources.displayMetrics.density }
            val first = now()
            val (offset, scale, bottom) = evaluate("(r => [visualViewport.offsetTop, visualViewport.scale, r.bottom])(document.getElementById('field').getBoundingClientRect()).join(' ')")
                ?.trim('"')?.split(' ')?.map(String::toDouble) ?: error("no page state")
            val keyboard = minOf(first, now())
            val (viewAt, height) = onMain { IntArray(2).also(page.view::getLocationOnScreen)[1] to decor.height }
            return viewAt + (bottom - offset) * density * scale - (height - keyboard)
        }

        override fun close() = onMain { ViewCompat.setWindowInsetsAnimationCallback(decor, null) }
    }

    /**
     * Android only: a back swipe begun and let go with the keyboard up keeps the field at the page's
     * bottom edge above the keyboard throughout. As the swipe starts, the keyboard's end turns to
     * hidden, while the keyboard itself dips only a little with the finger and comes back up as it
     * lets go: the page makes room for the keyboard where it is, never for where it would end, so it
     * doesn't grow under a keyboard still on screen.
     */
    @Test
    fun testAndroidOnlyABackSwipeLetGoLeavesTheFieldAboveTheKeyboard() {
        val wasGestural = Settings.Secure.getInt(instrumentation.targetContext.contentResolver, "navigation_mode", 0) == 2
        withSoftKeyboard(animated = true) {
            val keyboard = KeyboardAsItMoves()
            try {
                navigation("gestural")
                loadPage(bottomPage, "bottom field")
                typeInTheField()
                waitOutTheGuard()
                val before = belowTheKeyboard("with the keyboard up")
                assertTrue("the field under the keyboard before the swipe, by $before px", before <= 2)
                var deepest = Double.NEGATIVE_INFINITY
                // The swipe has taken the keyboard once its end reads hidden. Android 16 moves the
                // keyboard with every back swipe; before it, the swipe may leave the keyboard be.
                // Android's back gesture now and then calls off an injected swipe before the app
                // sees it, so on Android 16 one that took nothing is drawn again, up to three times.
                var taken = false
                repeat(if (Build.VERSION.SDK_INT >= 36) 3 else 1) {
                    if (!taken) taken = backSwipeLetGo(each = { deepest = maxOf(deepest, keyboard.fieldBelow()) }) { inset(WindowInsetsCompat.Type.ime()).bottom == 0 }
                }
                if (Build.VERSION.SDK_INT >= 36) assertTrue("the back swipe never took the keyboard", taken)
                assertTrue("the field under the keyboard during the swipe, by as much as $deepest px", deepest <= 2)
                waitOutTheGuard()
                val after = belowTheKeyboard("after the let-go")
                assertEquals("the page's room for the keyboard", inset(WindowInsetsCompat.Type.ime()).bottom, viewGap())
                assertTrue("the field under the keyboard after the let-go, by $after px", after <= 2)
            } finally {
                keyboard.close()
                navigation(if (wasGestural) "gestural" else "threebutton")
            }
        }
    }

    /**
     * A page that covers the screen gets the navigation bar's height as `env(safe-area-inset-bottom)`
     * to pad its own bottom bar by, behind the gesture handle and three-button navigation, as
     * building-apps.md tells its authors. From Android 11: WebView on Android 10 reports it as 0.
     */
    @SdkSuppress(minSdkVersion = 30)
    @Test
    fun testACoverPageGetsTheBottomSafeArea() {
        val density = onMain { page.view.resources.displayMetrics.density.toDouble() }
        val wasGestural = Settings.Secure.getInt(instrumentation.targetContext.contentResolver, "navigation_mode", 0) == 2
        try {
            for (mode in listOf("gestural", "threebutton")) {
                navigation(mode)
                loadComposerPage(cover = true)
                val bar = inset(WindowInsetsCompat.Type.navigationBars()).bottom / density
                assertTrue("$mode navigation has a bottom bar: $bar dp", bar > 0)
                val env = { number("parseFloat(getComputedStyle(document.getElementById('bar')).paddingBottom)") }
                waitFor("env(safe-area-inset-bottom) at the bar's $bar dp with $mode navigation") { kotlin.math.abs(env() - kotlin.math.ceil(bar)) <= 1 }
            }
        } finally {
            navigation(if (wasGestural) "gestural" else "threebutton")
        }
    }

    @Test
    fun testTheKeyboardReachesNothingInThePageUnderTheLock() {
        evaluate("document.getElementById('field').focus()")
        waitFor("the field focused") { evaluate("document.activeElement.id") == "\"field\"" }
        lock()
        for (key in listOf(KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_B, KeyEvent.KEYCODE_SPACE)) {
            press(key)
        }
        // Enter or Space may have pressed the lock screen's own Unlock; its prompt goes first.
        Thread.sleep(1_000)
        closeThePrompt()
        unlock()
        assertEquals("no key reached the page", 0.0, number("window.keys"), 0.0)
        assertEquals("nothing typed", "\"\"", evaluate("document.getElementById('field').value"))
        assertEquals("ready", evaluate("document.title")?.trim('"'))

        // Unlocked, the same keys do reach it, so the check above means something.
        tap(element("field"))
        waitFor("the field focused again") { evaluate("document.activeElement.id") == "\"field\"" }
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_X)
        waitFor("a key in the page") { number("window.keys") > 0 }
    }

    /**
     * A picker, the choice made in it before the lock, and what takes that choice. A select's list
     * closes as its page leaves the window; the pickers stay open.
     */
    private class Picker(val opens: String, val value: String, val was: String, val choice: String?, val takes: String, val chosen: String, val staysOpen: Boolean = true, val atEnd: Boolean = false)

    /** The lock holds a share's picker back and stops a send, with the item kept for after it. */
    @Test
    fun testTheLockHoldsAShareAndItsSend() {
        val item = ShareItem(text = "Soup")
        try {
            lock()
            onMain {
                model.shareHandoff.write(item)
                model.shareMayShow()
                assertNull(model.router.shareItem.value)
                assertNull(model.router.sheet.value)
            }
            runBlocking { model.lock.unlock(fingerprint) }
            waitFor("the picker past the lock") { onMain { model.router.sheet.value == RootSheet.Share } }
            assertEquals(app.id, onMain { model.shareMaySend(item, app)?.id })
            onMain { model.lock.lock() }
            assertNull(onMain { model.shareMaySend(item, app) })
            assertEquals(item, onMain { model.shareHandoff.read() })
        } finally {
            runBlocking { model.lock.unlock(fingerprint) }
            onMain {
                model.router.sheet.value = null
                model.shareHandoff.delete()
            }
        }
    }

    /** Any app can send a share, so while its picker shows, the activity's window drops a tap through another app's overlay, and it stops once the picker closes. */
    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun testTheSharePickerGuardsItsWindowFromOverlays() {
        var window: View? = null
        scenario.onActivity { window = it.window.decorView }
        val guarded = { onMain { window!!.filterTouchesWhenObscured } }
        try {
            assertFalse("no guard before the picker", guarded())
            onMain {
                model.shareHandoff.write(ShareItem(text = "Soup"))
                model.shareMayShow()
            }
            waitFor("the picker") { onMain { model.router.sheet.value == RootSheet.Share } }
            waitFor("the picker's window guarded") { guarded() }
            onMain { model.router.sheet.value = null }
            waitFor("the guard gone with the picker") { !guarded() }
        } finally {
            onMain {
                model.router.sheet.value = null
                model.shareHandoff.delete()
            }
        }
    }

    /** A share past its time goes as Ovenlight comes back, with the lock on and before any unlock. */
    @Test
    fun testADayOldShareGoesAsOvenlightComesBack() {
        try {
            onMain {
                model.shareHandoff.write(ShareItem(text = "Soup"))
                assertTrue(model.shareHandoff.file.setLastModified(System.currentTimeMillis() - 25 * 60 * 60 * 1000))
            }
            leaveAndComeBackLocked()
            assertTrue("locked", onMain { model.lock.isLocked.value })
            assertNull(onMain { model.shareHandoff.read() })
        } finally {
            onMain { model.shareHandoff.delete() }
        }
    }

    /**
     * WebView's select lists and pickers are windows of their own, which leaving composition
     * doesn't close, and nothing reaches one a closed shadow root holds. Whatever a page left
     * open stays under the lock window, on both ways in: the lock is the topmost window, and a tap
     * where the picker's Set was changes nothing. After the unlock the picker is still open, as on
     * iOS, and the same tap does set it, so the tap above was in the right place.
     */
    @Test
    fun testAPickerLeftOpenStaysUnderTheLock() {
        val pickers = listOf(
            Picker("pick", "document.getElementById('pick').value", "Alpha option", null, "Beta option", "Beta option", staysOpen = false),
            Picker("when", "document.getElementById('when').value", "2026-03-05", "10 March 2026", "SET", "2026-03-10", atEnd = true),
            Picker("inner", "window.closedDate.value", "2026-03-05", "10 March 2026", "SET", "2026-03-10", atEnd = true),
            Picker("tint", "document.getElementById('tint').value", "#336699", "Red", "Set", "#ff0000"),
        )
        for (comingBack in listOf(false, true)) for (picker in pickers) {
            val way = if (comingBack) "coming back locked" else "locked in place"
            evaluate("${picker.value} = '${picker.was}'")
            tap(element(picker.opens, picker.atEnd))
            waitFor("${picker.opens}'s picker") { find(picker.takes) != null }
            picker.choice?.let { tap(find(it) ?: error("no ${picker.choice}")) }
            val takes = find(picker.takes) ?: error("no ${picker.takes}")
            if (comingBack) leaveAndComeBackLocked() else lock()
            closeThePrompt()
            val top = topWindow()
            assertTrue("${picker.opens}, $way: the lock isn't the topmost window: $top", "Ovenlight is locked" in top)
            val reachable = screen()
            assertFalse("${picker.opens}, $way: its picker within TalkBack's reach: $reachable", picker.takes in reachable)
            tap(takes)
            Thread.sleep(500)
            // The tap may have pressed the lock screen's own Unlock.
            closeThePrompt()
            unlock()
            assertEquals("${picker.opens}, $way: set under the lock", "\"${picker.was}\"", evaluate(picker.value))
            if (!picker.staysOpen) continue
            waitFor("${picker.opens}'s picker after the unlock, $way") { find(picker.takes) != null }
            tap(takes)
            waitFor("${picker.opens}, $way: set after the unlock") { evaluate(picker.value) == "\"${picker.chosen}\"" }
            waitFor("${picker.opens}'s picker to close") { find(picker.takes) == null }
        }
    }

    /** A text or display size change while locked keeps the lock's window: Compose would make it anew, with a frame between. */
    @Test
    fun testTheLockKeepsItsWindowThroughATextSizeChange() {
        lock()
        var activityWindow: View? = null
        scenario.onActivity { activityWindow = it.window.decorView }
        // With no picker open, the lock's is the one window shown besides the activity's own.
        val lockWindow = { onMain { WindowInspector.getGlobalWindowViews().single { it !== activityWindow && it.isShown } } }
        val before = lockWindow()
        val shell = { command: String -> instrumentation.uiAutomation.executeShellCommand(command).close() }
        try {
            shell("settings put system font_scale 1.3")
            waitFor("the new text size") { onMain { page.view.resources.configuration.fontScale } == 1.3f }
            Thread.sleep(1_000)
            assertTrue("the same lock window", lockWindow() === before)
        } finally {
            shell("settings put system font_scale 1.0")
        }
    }

    // The keyboard after the unlock

    /** Whether Android shows the soft keyboard over Ovenlight's window. */
    /** Whether the soft keyboard shows over the page at any moment in the next [millis]. */
    private fun keyboardShowsAtAllFor(millis: Long): Boolean {
        val until = SystemClock.uptimeMillis() + millis
        while (SystemClock.uptimeMillis() < until) if (keyboardShows()) return true else Thread.sleep(20)
        return false
    }

    private fun keyboardShows() = onMain { ViewCompat.getRootWindowInsets(page.view)?.isVisible(WindowInsetsCompat.Type.ime()) == true }

    /** Taps the page's field (or the element [id] that holds one), types in it and waits for the soft keyboard over it. */
    private fun typeInTheField(id: String = "field") {
        lateinit var window: Window
        scenario.onActivity { window = it.window }
        tap(element(id))
        waitFor("the field focused") { evaluate("document.activeElement.id") == "\"$id\"" }
        onMain { WindowCompat.getInsetsController(window, page.view).show(WindowInsetsCompat.Type.ime()) }
        waitFor("the keyboard", millis = 30_000) { keyboardShows() }
        evaluate("document.getElementById('field').value = 'milk'")
    }

    /** The page back in the window with its field focused, then a wait past the keyboard's time to come back. */
    private fun waitOutTheKeyboard() {
        waitFor("the page focused in a focused window") { onMain { page.view.hasWindowFocus() && page.view.isFocused } }
        Thread.sleep(3_000)
    }

    /** A field that had the keyboard as the person locked Ovenlight gets it back once they unlock, with what they typed. */
    @Test
    fun testAFieldThatHadTheKeyboardHasItBackAfterTheUnlock() {
        withSoftKeyboard {
            typeInTheField()
            lock()
            closeThePrompt()
            assertFalse("the keyboard under the lock", keyboardShows())
            unlock()
            waitFor("the keyboard back after the unlock", millis = 10_000) { keyboardShows() }
            assertEquals("field", evaluate("document.activeElement.id")?.trim('"'))
            assertEquals("milk", evaluate("document.getElementById('field').value")?.trim('"'))
        }
    }

    /** A field that had the keyboard as Ovenlight left gets it back once the person unlocks, with what they typed. */
    @Test
    fun testAFieldThatHadTheKeyboardAsOvenlightLeftHasItBack() {
        withSoftKeyboard {
            typeInTheField()
            leaveAndComeBackLocked()
            closeThePrompt()
            Thread.sleep(2_000)
            assertFalse("the keyboard under the lock", keyboardShows())
            unlock()
            waitFor("the keyboard back after the unlock", millis = 10_000) { keyboardShows() }
            assertEquals("field", evaluate("document.activeElement.id")?.trim('"'))
            assertEquals("milk", evaluate("document.getElementById('field').value")?.trim('"'))
        }
    }

    /** A page that rewrites its address as the person types (history.replaceState) hasn't moved: its field gets the keyboard back. */
    @Test
    fun testAPageThatRewritesItsAddressAsThePersonTypesHasItsKeyboardBack() {
        withSoftKeyboard {
            evaluate("document.getElementById('field').addEventListener('input', e => history.replaceState(null, '', '?q=' + e.target.value))")
            typeInTheField()
            val before = onMain { page.view.pageChanges }
            press(KeyEvent.KEYCODE_S)
            waitFor("the address rewritten") { evaluate("location.search") == "\"?q=milks\"" && onMain { page.view.pageChanges } > before }
            leaveAndComeBackLocked()
            closeThePrompt()
            unlock()
            waitFor("the keyboard back after the unlock", millis = 10_000) { keyboardShows() }
            assertEquals("field", evaluate("document.activeElement.id")?.trim('"'))
        }
    }

    /** A field in an open shadow root that had the keyboard gets it back, and the next key lands in it. */
    @Test
    fun testAFieldInAShadowRootHasItsKeyboardBack() {
        evaluate(
            "{ const host = document.createElement('div'); host.id = 'outer'; host.attachShadow({ mode: 'open' }).innerHTML = " +
                "\"<input id=inner style='font-size:24px;width:100%;height:80px;box-sizing:border-box'>\"; " +
                "document.getElementById('field').before(host); }",
        )
        theInnerFieldHasItsKeyboardBack("document.getElementById('outer').shadowRoot")
    }

    /** A field in a frame of the page's own that had the keyboard gets it back, and the next key lands in it. */
    @Test
    fun testAFieldInAFrameHasItsKeyboardBack() {
        evaluate(
            "{ const f = document.createElement('iframe'); f.id = 'outer'; f.style.cssText = 'display:block;border:0;width:80%;height:80px'; " +
                "f.srcdoc = \"<body style='margin:0'><input id=inner style='font-size:24px;width:100%;height:80px;box-sizing:border-box'>\"; " +
                "document.getElementById('field').before(f); }",
        )
        waitFor("the frame's field") { evaluate("!!document.getElementById('outer').contentDocument?.getElementById('inner')") == "true" }
        theInnerFieldHasItsKeyboardBack("document.getElementById('outer').contentDocument")
    }

    /** Types in the field inside the page's element `outer`, whose own root is [inside], then leaves, comes back locked and unlocks. */
    private fun theInnerFieldHasItsKeyboardBack(inside: String) {
        withSoftKeyboard {
            typeInTheField("outer")
            waitFor("the inner field focused") { evaluate("$inside.activeElement?.id") == "\"inner\"" }
            leaveAndComeBackLocked()
            closeThePrompt()
            unlock()
            waitFor("the keyboard back after the unlock", millis = 10_000) { keyboardShows() }
            press(KeyEvent.KEYCODE_S)
            waitFor("the key in the inner field") { evaluate("$inside.getElementById('inner').value") == "\"s\"" }
        }
    }

    /** The keyboard that comes back after the unlock types into the field, where it left off. */
    @Test
    fun testAPageFieldThatHadTheKeyboardHasItsCaretBack() {
        withSoftKeyboard {
            typeInTheField()
            leaveAndComeBackLocked()
            closeThePrompt()
            unlock()
            waitFor("the keyboard back after the unlock", millis = 10_000) { keyboardShows() }
            press(KeyEvent.KEYCODE_S)
            waitFor("the key in the field") { evaluate("document.getElementById('field').value") == "\"milks\"" }
        }
    }

    /**
     * A field at the page's bottom edge comes back above the keyboard after the unlock, as it was
     * when the person locked: the keyboard's show scrolls the field above it as the page makes room.
     * Measured as testTheKeyboardKeepsTheFocusedFieldInView measures, with the keyboard sliding as on a phone.
     */
    @Test
    fun testAFieldAtTheBottomComesBackAboveTheKeyboard() {
        loadPage(bottomPage, "bottom field")
        withSoftKeyboard(animated = true) {
            typeInTheField()
            val before = belowTheKeyboard("with the keyboard up")
            assertTrue("the field under the keyboard before the lock, by $before px", before <= 2)
            leaveAndComeBackLocked()
            closeThePrompt()
            unlock()
            waitFor("the keyboard back after the unlock", millis = 10_000) { keyboardShows() }
            val after = belowTheKeyboard("after the unlock")
            assertTrue("the field under the keyboard after the unlock, by $after px", after <= 2)
        }
    }

    /** How far the bottom of the page's field ends below the keyboard's top, in screen pixels, once the page settles. */
    private fun belowTheKeyboard(moment: String): Double {
        val density = onMain { page.view.resources.displayMetrics.density }
        var last = emptyList<Double>()
        waitFor("the page to settle $moment") {
            Thread.sleep(400)
            val seen = evaluate("(r => [visualViewport.offsetTop, visualViewport.scale, r.bottom])(document.getElementById('field').getBoundingClientRect()).join(' ')")
                ?.trim('"')?.split(' ')?.map(String::toDouble) ?: error("no page state")
            val keyboardTop = onMain { page.view.rootView.height } - inset(WindowInsetsCompat.Type.ime()).bottom
            val now = seen + viewTop().toDouble() + keyboardTop.toDouble()
            (now == last).also { last = now }
        }
        val (offset, scale, bottom, viewAt, keyboardTop) = last
        return viewAt + (bottom - offset) * density * scale - keyboardTop
    }

    // The guard that brings the focused field back into view (FieldInViewGuard)

    /**
     * The keyboard up and the page's room for it made, then a wait past the longest the guard may take
     * to move the page: twice its bound, the script's wait for the viewport and then for Chromium.
     */
    private fun waitOutTheGuard() {
        waitFor("the keyboard up and the page above it", millis = 10_000) {
            val keyboard = inset(WindowInsetsCompat.Type.ime()).bottom
            keyboardShows() && keyboard > 0 && viewGap() == keyboard
        }
        Thread.sleep(2 * FIELD_BACK_BOUND_MILLIS + 300L)
    }

    /**
     * Counts the page's calls to scrollIntoView in `window.guardMoves`, from now on. The test pages
     * make none and Chromium's own scroll to the field goes another way, so each is the guard's.
     */
    private fun countTheGuardsMoves() = evaluate(
        "window.guardMoves = 0; { const was = Element.prototype.scrollIntoView; " +
            "Element.prototype.scrollIntoView = function (...a) { window.guardMoves++; return was.apply(this, a); }; }",
    )

    /**
     * Android only: a field at the page's bottom edge comes back above the keyboard on every
     * return from the lock, five times over behind the gesture handle and three-button navigation,
     * with the keyboard moving in one step and sliding as on a phone, and the page ends where a tap
     * would have put it: scrolled as far as it goes.
     */
    @Test
    fun testAndroidOnlyAFieldAtTheBottomComesBackAboveTheKeyboardOnEveryReturn() {
        lateinit var window: Window
        scenario.onActivity { window = it.window }
        val wasGestural = Settings.Secure.getInt(instrumentation.targetContext.contentResolver, "navigation_mode", 0) == 2
        val misses = mutableListOf<String>()
        try {
            for (animated in listOf(false, true)) withSoftKeyboard(animated) {
                for (mode in listOf("gestural", "threebutton")) {
                    navigation(mode)
                    loadPage(bottomPage, "bottom field")
                    typeInTheField()
                    for (n in 1..5) {
                        val how = "return $n, $mode navigation, animations ${if (animated) "on" else "off"}"
                        leaveAndComeBackLocked()
                        closeThePrompt()
                        unlock()
                        waitFor("the keyboard back, $how", millis = 10_000) { keyboardShows() }
                        waitOutTheGuard()
                        val below = belowTheKeyboard(how)
                        val scrolled = number("scrollY")
                        val furthest = number("document.scrollingElement.scrollHeight - innerHeight")
                        if (below > 2) misses += "the field under the keyboard by $below px: $how"
                        if (Math.abs(scrolled - furthest) > 1) misses += "scrollY $scrolled, not the furthest, $furthest: $how"
                    }
                    onMain { WindowCompat.getInsetsController(window, page.view).hide(WindowInsetsCompat.Type.ime()) }
                    waitFor("the keyboard gone") { !keyboardShows() }
                }
            }
        } finally {
            navigation(if (wasGestural) "gestural" else "threebutton")
        }
        assertTrue(misses.joinToString("\n"), misses.isEmpty())
    }

    /**
     * Android only: a keyboard already coming up as a field takes the focus leaves the field in view, on
     * every page the keyboard tests use, behind the gesture handle and three-button navigation, with the
     * keyboard moving in one step and sliding as on a phone. On Android 16 Chromium makes its one scroll
     * then while the page is still its full height, and none as the page shrinks. On Android 14 and 15,
     * read in source and not run, Chromium's own show can be answered after the page has shrunk, and
     * then it makes no scroll at all. Either way the field comes into view by the guard alone, and the
     * guard moves no page whose field is in view already. The pages with a low field include an app
     * shell that scrolls inside itself, one fixed to the screen, and one laid out wider than the screen
     * and shown zoomed out, as a page with no viewport tag is. Each row logs how long after the page
     * made room the field came into view, which is what a person waits there.
     */
    @Test
    fun testAndroidOnlyAKeyboardUpBeforeTheFocusLeavesTheFieldInView() {
        lateinit var window: Window
        scenario.onActivity { window = it.window }
        val ime = WindowInsetsCompat.Type.ime()
        val pages = listOf(
            Triple("the composer page", "composer") { loadComposerPage(cover = false) },
            Triple("a page laid out by its height", "inflow") { loadComposerPage(cover = false) },
            Triple("a cover page", "composer") { loadComposerPage(cover = true) },
            Triple("an ordinary page", "field") { loadPage(lowFieldPage, "low field") },
            Triple("a page's bottom edge", "field") { loadPage(bottomPage, "bottom field") },
            Triple("an app shell", "field") { loadPage(shellPage("app shell", "<body style='margin:0;height:100dvh;overflow:hidden'>", ""), "app shell") },
            Triple("a fixed app shell", "field") { loadPage(shellPage("fixed shell", "<body style='margin:0'><div style='position:fixed;inset:0'>", "</div>"), "fixed shell") },
            Triple("a page with no viewport tag", "field") { loadPage(zoomedOutPage, "zoomed out") },
        )
        // From the frame where the page first gets shorter, the start of the last run of frames
        // with the field wholly in the visual viewport, by the page's clock.
        fun watch(field: String) = "(() => { const tall = () => visualViewport.height * visualViewport.scale, full = tall(), " +
            "el = document.getElementById('$field'); window.fieldWait = { resized: null, inView: null }; const frame = now => { const w = fieldWait; " +
            "if (w.resized === null && tall() < full - 1) w.resized = now; " +
            "if (w.resized !== null) { const r = el.getBoundingClientRect(), v = visualViewport; " +
            "w.inView = r.top >= v.offsetTop - 1 && r.bottom <= v.offsetTop + v.height + 1 ? w.inView ?? now : null; } " +
            "requestAnimationFrame(frame); }; requestAnimationFrame(frame); return true; })()"
        val wasGestural = Settings.Secure.getInt(instrumentation.targetContext.contentResolver, "navigation_mode", 0) == 2
        val misses = mutableListOf<String>()
        try {
            for (animated in listOf(false, true)) withSoftKeyboard(animated) {
                for (mode in listOf("gestural", "threebutton")) for ((name, field, open) in pages) {
                    val how = "$name, $mode navigation, animations ${if (animated) "on" else "off"}"
                    navigation(mode)
                    open()
                    countTheGuardsMoves()
                    assertEquals("true", evaluate(watch(field)))
                    // A tap away from the field, so the page may bring the keyboard up for a focus() as for a tap.
                    // A page that can zoom holds a tap's click 300 ms for a second tap, and a late click blurs the field.
                    evaluate("window.tapped = false; addEventListener('click', () => { window.tapped = true }, { capture: true, once: true })")
                    tap(onMain { IntArray(2).also(page.view::getLocationOnScreen).let { it[0] + page.view.width * 0.25f to it[1] + page.view.height * 0.25f } })
                    waitFor("the tap's click on the page, $how") { evaluate("window.tapped") == "true" }
                    onMain {
                        WindowCompat.getInsetsController(window, page.view).show(ime)
                        page.view.evaluateJavascript("document.getElementById('$field').focus()", null)
                    }
                    waitFor("the field focused, $how") { evaluate("document.activeElement.id") == "\"$field\"" }
                    waitOutTheGuard()
                    val (resized, inView, moves) = evaluate("[fieldWait.resized, fieldWait.inView, guardMoves].join(' ')")
                        ?.trim('"')?.split(' ')?.map(String::toDoubleOrNull) ?: error("no page state")
                    val took = if (resized != null && inView != null) "${Math.round(inView - resized)} ms" else "never"
                    Log.i("OvenlightTest", "the field in view $took after the page made room: $how")
                    val facts = "$how: in view $took after the page made room, the guard moved the page ${moves?.toInt()} times"
                    if (resized == null) {
                        // Whether a keyboard inset reached the window, and whether the view made room for it.
                        val (viewHeight, windowHeight) = onMain { page.view.height to page.view.rootView.height }
                        misses += "the page never made room: $facts; the root's keyboard inset ${inset(ime).bottom} px, the view $viewHeight px of a window $windowHeight px tall, ${viewGap()} px above its bottom"
                    }
                    if (inView == null) misses += "the field out of view: $facts"
                    if (field != "field" && moves != 0.0) misses += "the guard moved a page whose field was in view: $facts"
                    onMain { WindowCompat.getInsetsController(window, page.view).hide(ime) }
                    waitFor("the keyboard gone, $how", millis = 30_000) { !keyboardShows() && inset(ime).bottom == 0 }
                    evaluate("document.activeElement.blur()")
                }
            }
        } finally {
            navigation(if (wasGestural) "gestural" else "threebutton")
        }
        assertTrue(misses.joinToString("\n"), misses.isEmpty())
    }

    /**
     * Android only: a field a page focuses as its prompt closes ends in view when the keyboard
     * stays up for it, as Android 10 keeps it now and then. The page made room for the prompt's
     * keyboard while the prompt was up, so the field comes into view by the guard alone, once the
     * prompt is answered. Five prompts, each answered with its own keyboard up, the keyboard
     * sliding as on a phone.
     */
    @Test
    fun testAndroidOnlyAFieldFocusedAsAPromptClosesEndsInView() {
        lateinit var window: Window
        scenario.onActivity { window = it.window }
        val ime = WindowInsetsCompat.Type.ime()
        val answer = instrumentation.targetContext.getString(R.string.page_prompt_field)
        val misses = mutableListOf<String>()
        var kept = 0
        withSoftKeyboard(animated = true) {
            for (i in 1..5) {
                loadPage(lowFieldPage, "low field")
                evaluate("setTimeout(() => { prompt('Name'); document.getElementById('field').focus() })")
                waitFor("prompt $i") { find(answer) != null }
                tap(find(answer)!!)
                waitFor("prompt $i's keyboard", millis = 10_000) { keyboardShows() }
                // The keyboard and the page under the prompt settled.
                Thread.sleep(1_500)
                tap(find("OK")!!)
                waitFor("the page's field focused after prompt $i") { evaluate("document.activeElement.id") == "\"field\"" }
                Thread.sleep(2 * FIELD_BACK_BOUND_MILLIS + 300L)
                if (keyboardShows()) {
                    kept++
                    val under = belowTheKeyboard("after prompt $i")
                    if (under > 2) misses += "prompt $i: the field's bottom $under px under the keyboard"
                }
                onMain { WindowCompat.getInsetsController(window, page.view).hide(ime) }
                waitFor("the keyboard gone after prompt $i", millis = 30_000) { !keyboardShows() && inset(ime).bottom == 0 }
                evaluate("document.activeElement.blur()")
            }
        }
        Log.i("OvenlightTest", "the keyboard stayed up for the page's field after $kept of 5 prompts")
        assertTrue(misses.joinToString("\n"), misses.isEmpty())
    }

    /**
     * Android only: a keyboard put away with no touch, as Back puts it away, before the guard has
     * moved the page leaves the page where it is. Here the page scrolls itself away from its focused
     * field as it gets shorter, and the keyboard goes inside the guard's wait. The page logs when it
     * grew back and each call that brings an element into view, so the test judges their order, not
     * the clock: a move before the page grew back means the hide came too late to tell, and the try
     * runs again, up to three times.
     */
    @Test
    fun testAndroidOnlyAKeyboardGoneBeforeTheGuardMovesLeavesThePage() {
        lateinit var window: Window
        scenario.onActivity { window = it.window }
        val ime = WindowInsetsCompat.Type.ime()
        val scrollsAway = """
            <!doctype html><meta name=viewport content='width=device-width, initial-scale=1'>
            <title>scrolls away</title><body style='margin:0'>
            <input id=field aria-label='Top field' style='display:block;width:100%;height:48px;box-sizing:border-box;margin:0;font-size:20px'>
            <div style='height:3000px'></div>
            <script>
                const full = innerHeight, was = Element.prototype.scrollIntoView;
                window.moves = [];
                Element.prototype.scrollIntoView = function (...a) { moves.push(performance.now()); return was.apply(this, a); };
                visualViewport.addEventListener('resize', () => {
                    const h = visualViewport.height;
                    if (window.shrunk === undefined) { if (h < full - 1) { window.shrunk = h; scrollTo(0, 2000); } }
                    else if (window.grew === undefined && h > shrunk + 1) window.grew = performance.now();
                });
            </script>
        """.trimIndent()
        withSoftKeyboard {
            for (attempt in 1..3) {
                loadPage(scrollsAway, "scrolls away")
                // A tap away from the field first, as in testAndroidOnlyAKeyboardUpBeforeTheFocusLeavesTheFieldInView.
                evaluate("window.tapped = false; addEventListener('click', () => { window.tapped = true }, { capture: true, once: true })")
                tap(onMain { IntArray(2).also(page.view::getLocationOnScreen).let { it[0] + page.view.width * 0.5f to it[1] + page.view.height * 0.5f } })
                waitFor("the tap's click on the page") { evaluate("window.tapped") == "true" }
                onMain {
                    WindowCompat.getInsetsController(window, page.view).show(ime)
                    page.view.evaluateJavascript("document.getElementById('field').focus()", null)
                }
                waitFor("the page scrolled away as it got shorter", millis = 10_000) { evaluate("window.shrunk !== undefined") == "true" }
                // Past the guard's start, which waits for the view to take its size.
                Thread.sleep(100)
                onMain { WindowCompat.getInsetsController(window, page.view).hide(ime) }
                waitFor("the keyboard gone", millis = 10_000) { !keyboardShows() && inset(ime).bottom == 0 }
                Thread.sleep(2 * FIELD_BACK_BOUND_MILLIS + 300L)
                val (grew, before, after) = evaluate("(g => [window.grew ?? -1, moves.filter(t => t < g).length, moves.filter(t => t >= g).length].join(' '))(window.grew ?? Infinity)")
                    ?.trim('"')?.split(' ')?.map(String::toDouble) ?: error("no page state")
                assertTrue("the page never grew back once the keyboard went", grew >= 0)
                assertEquals("the guard's moves after the keyboard went", 0.0, after, 0.0)
                if (before == 0.0) return@withSoftKeyboard
                Log.i("OvenlightTest", "the guard moved the page before the hide reached it, try $attempt")
            }
            throw AssertionError("the hide never got in before the guard's move, in 3 tries")
        }
    }

    /**
     * A page that doesn't scroll itself, as an app shell is, opened by [opens] and closed by
     * [closes]: everything scrolls in a box as tall as the screen, with a field whose bottom is 600
     * CSS px down and more below it.
     */
    private fun shellPage(title: String, opens: String, closes: String) = """
        <!doctype html><meta name=viewport content='width=device-width, initial-scale=1'>
        <title>$title</title>$opens<div style='height:100%;overflow-y:auto'><div style='height:552px'>Notes</div>
        <input id=field aria-label='Shell field' style='display:block;width:100%;height:48px;box-sizing:border-box;margin:0;font-size:20px'>
        <div style='height:1500px'></div></div>$closes
    """.trimIndent()

    /**
     * A page with no viewport tag, which the WebView lays out 980 CSS px wide and shows zoomed out
     * to the screen's width, with its field at the bottom edge as [bottomPage] has it.
     */
    private val zoomedOutPage = """
        <!doctype html><title>zoomed out</title><body style='margin:0'><div id=notes>Notes</div>
        <input id=field aria-label='Zoomed out field' style='display:block;width:100%;height:80px;box-sizing:border-box;margin:0;font-size:40px'>
        <script>document.getElementById('notes').style.height = (innerHeight - 80) + 'px';</script>
    """.trimIndent()

    /**
     * Android only: a field a page keeps where no scroll reaches, as a terminal keeps the textarea
     * its keys go to, never moves the page: the guard leaves it where Chromium left it, with the
     * terminal at the bottom of the page in view.
     */
    @Test
    fun testAndroidOnlyAFieldKeptOffThePageNeverMovesIt() {
        lateinit var window: Window
        scenario.onActivity { window = it.window }
        val terminal = """
            <!doctype html><meta name=viewport content='width=device-width, initial-scale=1'>
            <title>terminal</title><body style='margin:0'><div style='height:2000px'>Scrollback</div>
            <div id=terminal style='height:120px;background:#111;color:#eee;font:16px monospace'>$ _</div>
            <textarea id=keys aria-label='Terminal input' style='position:absolute;left:-9999px;top:-9999px;width:1px;height:1px;opacity:0'></textarea>
            <script>document.getElementById('terminal').addEventListener('click', () => document.getElementById('keys').focus());</script>
        """.trimIndent()
        loadPage(terminal, "terminal")
        evaluate("scrollTo(0, document.scrollingElement.scrollHeight)")
        val atBottom = number("scrollY")
        countTheGuardsMoves()
        withSoftKeyboard(animated = true) {
            tap(element("terminal"))
            waitFor("the terminal's textarea focused") { evaluate("document.activeElement.id") == "\"keys\"" }
            onMain { WindowCompat.getInsetsController(window, page.view).show(WindowInsetsCompat.Type.ime()) }
            waitFor("the keyboard", millis = 30_000) { keyboardShows() }
            waitOutTheGuard()
            val scrolled = number("scrollY")
            assertEquals("the guard moved the page, scrollY $atBottom before the keyboard and $scrolled after", 0.0, number("window.guardMoves"), 0.0)
        }
    }

    /** The field gets the focus back only once the lock's window has gone and Ovenlight's has the focus. */
    @Test
    fun testTheFieldWaitsForTheLockScreenToGo() {
        withSoftKeyboard {
            typeInTheField()
            leaveAndComeBackLocked()
            closeThePrompt()
            val focusedAt = AtomicLong()
            scenario.onActivity {
                it.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener { has ->
                    if (has) focusedAt.compareAndSet(0, System.currentTimeMillis())
                }
            }
            // The page's own document.hasFocus() can't tell: the WebView says it has the focus while the lock's window does.
            evaluate(
                "window.touchedAt = 0; { const f = document.getElementById('field'); for (const m of ['blur', 'focus']) " +
                    "{ const was = f[m]; f[m] = function (...a) { window.touchedAt = window.touchedAt || Date.now(); return was.apply(this, a); }; } }",
            )
            unlock()
            waitFor("the keyboard back after the unlock", millis = 10_000) { keyboardShows() }
            val touchedAt = number("window.touchedAt").toLong()
            assertTrue("the field untouched", touchedAt > 0)
            assertTrue("the field touched with the lock's window up", focusedAt.get() in 1..touchedAt)
        }
    }

    /**
     * Coming back to the lock, nothing of the page takes the focus or a key, whatever the person
     * presses: the page is out of the window from the start.
     */
    @Test
    fun testTheLockComesUpAsOvenlightComesBack() {
        withSoftKeyboard {
            evaluate("window.focuses = 0; addEventListener('focus', () => { window.focuses++; }, true)")
            typeInTheField()
            evaluate("window.focuses = 0; window.keys = 0")
            leaveAndComeBackLocked()
            closeThePrompt()
            for (key in listOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_B, KeyEvent.KEYCODE_ENTER)) press(key)
            Thread.sleep(2_000)
            assertFalse("the page in the window under the lock", onMain { page.view.isAttachedToWindow })
            assertEquals("the page focused under the lock", 0.0, number("window.focuses"), 0.0)
            assertEquals("a key reached the page under the lock", 0.0, number("window.keys"), 0.0)
            assertFalse("the keyboard under the lock", keyboardShows())
        }
    }

    /** A field still focused whose keyboard the person put down gets none after the unlock. */
    @Test
    fun testAPageWithoutAnInputSessionGetsNothingBack() {
        withSoftKeyboard {
            typeInTheField()
            press(KeyEvent.KEYCODE_BACK)
            waitFor("the keyboard down") { !keyboardShows() }
            assertEquals("field", evaluate("document.activeElement.id")?.trim('"'))
            leaveAndComeBackLocked()
            closeThePrompt()
            unlock()
            waitOutTheKeyboard()
            assertFalse("a keyboard put down came back", keyboardShows())
        }
    }

    /** A cancelled or failed unlock leaves the keyboard down with the lock up, and the unlock after it brings it back. */
    @Test
    fun testAFailedUnlockGivesNothingBack() {
        val failing = object : Authenticator {
            override suspend fun authenticate() = Authenticator.Result.Failed("Not recognized")
        }
        withSoftKeyboard {
            typeInTheField()
            leaveAndComeBackLocked()
            // Closing the system's prompt cancels it.
            closeThePrompt()
            runBlocking { model.lock.unlock(failing) }
            Thread.sleep(2_000)
            assertTrue("locked", onMain { model.lock.isLocked.value })
            assertFalse("the page in the window", onMain { page.view.isAttachedToWindow })
            assertFalse("the keyboard after a failed unlock", keyboardShows())
            unlock()
            waitFor("the keyboard back after the unlock", millis = 10_000) { keyboardShows() }
        }
    }

    /**
     * A page that moves under the lock gets no keyboard after the unlock, though its field keeps
     * the focus, and the window's keyboard setting is as it was. Here it moves within its own
     * history, as a single-page app does: a new page, a reload or a Keep Warm copy going live is a
     * move too.
     */
    @Test
    fun testAPageThatLoadedUnderTheLockGivesNothingBack() {
        lateinit var window: Window
        scenario.onActivity { window = it.window }
        withSoftKeyboard {
            typeInTheField()
            val mode = onMain { window.attributes.softInputMode }
            leaveAndComeBackLocked()
            closeThePrompt()
            evaluate("history.pushState(null, '', '/elsewhere'); const f = document.getElementById('field'); f.blur(); f.focus()")
            assertEquals("/elsewhere", evaluate("location.pathname")?.trim('"'))
            unlock()
            assertFalse("a page that moved got the keyboard, if only for a moment", keyboardShowsAtAllFor(4_000))
            waitOutTheKeyboard()
            assertEquals("field", evaluate("document.activeElement.id")?.trim('"'))
            assertFalse("a page that moved got the keyboard", keyboardShows())
            assertEquals("the window's keyboard setting", mode, onMain { window.attributes.softInputMode })
        }
    }

    /**
     * A notification tapped under the lock for the open app leads to its page after the unlock,
     * with no keyboard, not even on the page before it while the new one is on its way.
     */
    @Test
    fun testAnUnlockThatLeadsElsewhereGivesNothingBack() {
        val arrives = CountDownLatch(1)
        page.testAnswers = { request ->
            if (!request.isForMainFrame || request.url.path != "/inbox") null
            else {
                arrives.await(30, TimeUnit.SECONDS)
                WebResourceResponse("text/html", "utf-8", "<title>inbox</title>".byteInputStream())
            }
        }
        try {
            withSoftKeyboard {
                typeInTheField()
                leaveAndComeBackLocked()
                closeThePrompt()
                onMain { model.router.openNotification(app.host, "/inbox", "laptop") }
                unlock()
                waitOutTheKeyboard()
                assertEquals("the page before the notification's", "ready", evaluate("document.title")?.trim('"'))
                assertFalse("the keyboard while the notification's page is on its way", keyboardShows())
                arrives.countDown()
                waitFor("the notification's page") { evaluate("document.title") == "\"inbox\"" }
                Thread.sleep(2_000)
                assertFalse("the keyboard after a notification", keyboardShows())
            }
        } finally {
            arrives.countDown()
            page.testAnswers = null
        }
    }

    /**
     * Sign-in, the owner's approval or a stuck node that came up under the lock puts the node's
     * screen over the page, which takes no keys under it: no keyboard and no focus come back. Here
     * it is the sign-in, as the owner's tailnet is forgotten.
     */
    @Test
    fun testAPageUnderTheNodesScreenGetsNothingBack() {
        val suffix = onMain { model.nodes.owner.magicDNSSuffixSeen }
        withSoftKeyboard {
            try {
                typeInTheField()
                leaveAndComeBackLocked()
                closeThePrompt()
                onMain { model.nodes.rememberOwnerSuffix(null) }
                unlock()
                waitFor("the node's screen over the page") {
                    onMain { page.view.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
                }
                assertFalse("the keyboard over the node's screen, if only for a moment", keyboardShowsAtAllFor(4_000))
                assertTrue("Ovenlight's window focused again", onMain { page.view.hasWindowFocus() })
                assertFalse("the page focused under the node's screen", onMain { page.view.isFocused })
            } finally {
                onMain { model.nodes.rememberOwnerSuffix(suffix) }
            }
        }
    }

    /**
     * A share that arrived under the lock shows its picker after the unlock in the app's place,
     * and the keyboard stays down then and once the person opens the app again.
     */
    @Test
    fun testAFieldUnderSomethingNewGivesNothingBack() {
        withSoftKeyboard {
            try {
                typeInTheField()
                // Giving the keyboard back takes the field's focus and gives it back (FOCUS_AGAIN). The page's own
                // focus events can't tell, since the page gets the focus again whenever Ovenlight's window does.
                evaluate("window.blurs = 0; const blur = HTMLElement.prototype.blur; HTMLElement.prototype.blur = function () { window.blurs++; return blur.call(this); }")
                leaveAndComeBackLocked()
                closeThePrompt()
                onMain {
                    model.shareHandoff.write(ShareItem(text = "Soup"))
                    model.shareMayShow()
                }
                runBlocking { model.lock.unlock(fingerprint) }
                waitFor("the picker past the lock") { onMain { model.router.sheet.value == RootSheet.Share } }
                Thread.sleep(2_000)
                assertFalse("the keyboard over the picker", keyboardShows())
                assertEquals("the field's focus taken and given back under the picker", 0.0, number("window.blurs"), 0.0)
                onMain {
                    model.router.sheet.value = null
                    model.shareHandoff.delete()
                }
                // The picker took the app's place: the person opens it again.
                onMain { model.router.open(app) }
                waitOutTheKeyboard()
                assertFalse("the keyboard once the app opened again", keyboardShows())
            } finally {
                onMain {
                    model.router.sheet.value = null
                    model.shareHandoff.delete()
                }
            }
        }
    }

    // A trip out and back

    /** Ovenlight's own Custom Tab or a picker: for its first minutes the page runs on, and nothing reloads it. */
    @Test
    fun testThePageRunsThroughAnExcursion() {
        val loaded = evaluate("String(window.loadedAt)")
        onMain { model.lifecycle.beginExcursion() }
        scenario.moveToState(Lifecycle.State.CREATED)
        val before = number("window.ticks")
        Thread.sleep(3_000)
        val during = number("window.ticks")
        scenario.moveToState(Lifecycle.State.RESUMED)
        waitFor("the page on screen again") { onMain { page.view.isAttachedToWindow && model.pool.onScreen == app.id } }
        // A page out of sight runs its timers at most once a second (Chromium's throttling of
        // hidden pages), but runs: Ovenlight pauses them only when the person leaves.
        assertTrue("its timers ran while away: $before to $during", during - before >= 2)
        assertEquals("not reloaded", loaded, evaluate("String(window.loadedAt)"))
        val back = number("window.ticks")
        Thread.sleep(1_000)
        assertTrue("and run on", number("window.ticks") - back >= 5)
    }

    /** Leaving pauses the page's timers; the return resumes them, without a reload. */
    @Test
    fun testThePageResumesAfterLeaving() {
        val loaded = evaluate("String(window.loadedAt)")
        scenario.moveToState(Lifecycle.State.CREATED)
        Thread.sleep(500)
        val before = number("window.ticks")
        Thread.sleep(3_000)
        val during = number("window.ticks")
        scenario.moveToState(Lifecycle.State.RESUMED)
        waitFor("the page on screen again") { onMain { page.view.isAttachedToWindow && model.pool.onScreen == app.id } }
        assertTrue("its timers paused while away: $before to $during", during - before <= 1)
        assertEquals("not reloaded", loaded, evaluate("String(window.loadedAt)"))
        val back = number("window.ticks")
        Thread.sleep(1_000)
        assertTrue("and resume", number("window.ticks") - back >= 5)
    }
}
