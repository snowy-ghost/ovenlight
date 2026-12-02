package com.snowyghost.ovenlight

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertTrue

// What the device tests share.

/** Runs [block] on the main thread and returns its value; what it throws, it throws here, on the test's thread. */
fun <T> onMain(block: () -> T): T {
    var result: Result<T>? = null
    InstrumentationRegistry.getInstrumentation().runOnMainSync { result = runCatching(block) }
    return result!!.getOrThrow()
}

/** Checks [condition] every 100 ms, and fails naming [what] if it isn't met within [millis]. */
fun waitFor(what: String, millis: Long = 15_000, condition: () -> Boolean) {
    val deadline = SystemClock.uptimeMillis() + millis
    while (SystemClock.uptimeMillis() < deadline) {
        if (condition()) return
        Thread.sleep(100)
    }
    throw AssertionError("timed out waiting for $what")
}

/**
 * The scenario's activity's state, or null while it is between two steady states, where
 * ActivityScenario throws instead of answering: a [waitFor] takes that as not yet.
 */
fun ActivityScenario<*>.steadyState(): Lifecycle.State? = try {
    state
} catch (between: NullPointerException) {
    if (between.message?.contains("transition is incomplete") != true) throw between
    null
}

/** Waits for WebView's set-up, starting it if nothing has: every page waits for it, and MainActivity shows nothing until then. */
fun webViewReady() {
    check(
        runBlocking {
            withContext(Dispatchers.Main) { WebViewSetup.start(InstrumentationRegistry.getInstrumentation().targetContext) }
            withTimeout(30_000) { WebViewSetup.ready() }
        },
    )
}

/** Runs [script] in [view] and returns its value, a string as itself and anything else as JSON. */
fun evaluate(view: WebView, script: String): String? {
    val done = CountDownLatch(1)
    var value: String? = null
    onMain { view.evaluateJavascript(script) { value = it; done.countDown() } }
    assertTrue("no answer from $script", done.await(10, TimeUnit.SECONDS))
    return when (val decoded = JSONTokener(value ?: "null").nextValue()) {
        is String -> decoded
        JSONObject.NULL -> null
        else -> decoded.toString()
    }
}

/**
 * The client of every web view a test makes, or the base of its own. The test views without a
 * profile share one renderer, and Android ends an idle one when too many processes wait (Android 10 keeps 16):
 * WebView then ends the whole process unless each view on it answers, so here the view goes
 * and only the test using it fails.
 */
open class TestWebViewClient : WebViewClient() {
    init {
        keepTheSharedRenderer()
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        Log.w("OvenlightTest", "a test view's renderer went (crashed: ${detail.didCrash()})")
        view.destroy()
        return true
    }
}

/**
 * Waits for a frame of [view]'s page as it is now to draw. A test acts as a person does, and a
 * person can't touch or type into a page that hasn't drawn: the first input to a page a test
 * loaded waits for this, or in the app's own window for its cover to lift. A page a test hosts
 * without putting it on screen stays paused, as AppPage leaves every page until the pool shows
 * it, and never draws: there is nothing to wait for.
 */
fun waitForAFrame(view: WebView) {
    val drawn = CountDownLatch(1)
    onMain { view.postVisualStateCallback(0, object : WebView.VisualStateCallback() { override fun onComplete(requestId: Long) = drawn.countDown() }) }
    assertTrue("no frame of the page drew", drawn.await(15, TimeUnit.SECONDS))
}

/** A real tap at a point on screen, which WebView counts as a user gesture. */
fun tap(at: Pair<Float, Float>) {
    val (x, y) = at
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val down = SystemClock.uptimeMillis()
    instrumentation.sendPointerSync(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0))
    instrumentation.sendPointerSync(MotionEvent.obtain(down, down + 50, MotionEvent.ACTION_UP, x, y, 0))
}

/** The Accessibility Test Framework's checks on every root showing, dialogs, menus and sheets included. */
fun ComposeTestRule.checkEveryRoot() = onAllNodes(isRoot()).fetchSemanticsNodes().indices.forEach { onAllNodes(isRoot())[it].tryPerformAccessibilityChecks() }

/**
 * One view without a profile that lives for the whole run, so the renderer the test views share
 * is never left without a view between one test's close and the next one's open, where Android
 * 10 ends it as an empty process just as the next test's view takes it. It loads nothing: a
 * second document in that renderer keeps a refused full screen request from ever settling on
 * WebView 154.
 */
private var rendererKeeper: WebView? = null

private fun keepTheSharedRenderer() {
    if (rendererKeeper != null) return
    rendererKeeper = WebView(InstrumentationRegistry.getInstrumentation().targetContext).apply {
        webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                rendererKeeper = null
                view.destroy()
                return true
            }
        }
    }
}

/** With `-e shots true`, saves what shows as `<name>.png` in the app's external files folder, for screenshots no real state can reach. */
fun ComposeTestRule.saveShot(name: String) {
    if (InstrumentationRegistry.getArguments().getString("shots") != "true") return
    val folder = InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)
    File(folder, "$name.png").outputStream().use { onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
}
