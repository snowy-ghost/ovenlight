package com.snowyghost.ovenlight

import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        Log.w("OvenlightTest", "a test view's renderer went (crashed: ${detail.didCrash()})")
        view.destroy()
        return true
    }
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
