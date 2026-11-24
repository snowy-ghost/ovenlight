package com.snowyghost.ovenlight

import android.Manifest
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.snowyghost.ovenlight.MediaCapturePolicy.MediaCaptureType
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.annotation.GraphicsMode

/** The download sheet and the capture prompt, in light, dark and at twice the text size. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageSheetsTests {
    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun grantOverlayHiding() {
        // The manifest's normal permission, which Robolectric doesn't grant by itself.
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
    }

    private val look = mutableStateOf(Look.Light)

    private fun show(content: @Composable () -> Unit) = composeRule.setContent { Looked(look.value, content) }

    private fun inEveryLook(check: () -> Unit) = composeRule.inEveryLook(look) { check(); composeRule.checkAccessibility() }

    private fun assertShows(vararg texts: String) = texts.forEach {
        composeRule.onNodeWithText(it).assertIsDisplayed()
        CopyRules.assertNeutral(it)
    }

    @Test
    fun testAFileOffersSaveShareAndOpen() {
        val chosen = mutableListOf<String>()
        show { DownloadSheetContent("Recipes export.csv", "2.1 kB", canOpen = true, { chosen += "save" }, { chosen += "share" }, { chosen += "open" }) }
        inEveryLook { assertShows("Recipes export.csv", "2.1 kB", "Save", "Share", "Open") }
        for (row in listOf("Save", "Share", "Open")) composeRule.onNode(hasText(row) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)).assertExists()
        composeRule.onNodeWithText("Save").performClick()
        composeRule.onNodeWithText("Share").performClick()
        composeRule.onNodeWithText("Open").performClick()
        assertEquals(listOf("save", "share", "open"), chosen)
    }

    @Test
    fun testAFileNothingOpensOffersSaveAndShare() {
        show { DownloadSheetContent("page.html", "312 B", canOpen = false, {}, {}, {}) }
        inEveryLook {
            assertShows("page.html", "Save", "Share")
            composeRule.onNodeWithText("Open").assertDoesNotExist()
        }
    }

    /** Android only: a sheet in a run of them offers the page's way out, as its dialogs do. */
    @Test
    fun testASheetInARunOffersTheWayOut() {
        var checked by mutableStateOf(false)
        show {
            DownloadSheetContent("note.txt", "18 B", canOpen = true, {}, {}, {}) {
                QuietChoice(checked, Modifier.padding(horizontal = 16.dp)) { checked = it }
            }
        }
        inEveryLook { assertShows("note.txt", "Save", "Share", "Open", "Don’t let this app show more dialogs") }
        composeRule.onNodeWithText("Don’t let this app show more dialogs").performClick()
        assertTrue(checked)
    }

    @Test
    fun testThePromptNamesTheAppOrTheHostAsking() {
        val answers = mutableListOf<Boolean>()
        var prompt by mutableStateOf(PageCapture.Prompt(MediaCaptureType.Camera, null, DialogAnswer(false) { answers += it }))
        val window = showPrompt { prompt }
        inEveryLook { assertShows("Allow Recipe Box to use the camera?", "Allow", "Don’t allow") }
        composeRule.focus(window(), true)
        composeRule.onNodeWithText("Allow").performClick()
        assertEquals("Allow does nothing at first, so a page's double tap can't land on it", emptyList<Boolean>(), answers)
        ShadowSystemClock.advanceBy(Duration.ofMillis(PROMPT_DELAY_MILLIS))
        composeRule.onNodeWithText("Allow").performClick()
        assertEquals(listOf(true), answers)

        val expected = mapOf(
            PageCapture.Prompt(MediaCaptureType.Microphone, null, DialogAnswer(false) {}) to "Allow Recipe Box to use the microphone?",
            PageCapture.Prompt(MediaCaptureType.CameraAndMicrophone, null, DialogAnswer(false) {}) to "Allow Recipe Box to use the camera and microphone?",
            PageCapture.Prompt(MediaCaptureType.Camera, "meet.example.com", DialogAnswer(false) {}) to "meet.example.com, inside Recipe Box, wants to use the camera",
            PageCapture.Prompt(MediaCaptureType.Microphone, "meet.example.com", DialogAnswer(false) {}) to "meet.example.com, inside Recipe Box, wants to use the microphone",
            PageCapture.Prompt(MediaCaptureType.CameraAndMicrophone, "meet.example.com", DialogAnswer(false) {}) to
                "meet.example.com, inside Recipe Box, wants to use the camera and microphone",
        )
        for ((each, title) in expected) {
            prompt = each
            inEveryLook { assertShows(title) }
        }
    }

    /** Shows the camera question and reads whether its window drops touches through another app's overlay. */
    private fun promptGuarded(): Boolean {
        val window = showPrompt { PageCapture.Prompt(MediaCaptureType.Camera, null, DialogAnswer(false) {}) }
        return composeRule.runOnIdle { window().filterTouchesWhenObscured }
    }

    /** Android only: a page's prompt is Ovenlight's own, which an overlay can't tap. */
    @Test
    fun testThePromptGuardsItsWindowFromOverlays() = assertTrue(promptGuarded())

    /** Android only: as the join question, below 12 the guard would drop every tap under a screen-dimming app. */
    @Test
    @Config(sdk = [30])
    fun testThePromptTakesTapsUnderADimmerOnAndroid11() = assertFalse(promptGuarded())

    /**
     * Android only: below 12, where the window takes taps through another app's overlay, Allow
     * alone drops one and says why, while Don't allow takes it.
     */
    @Test
    @Config(sdk = [30])
    fun testAllowDropsATapThroughAnOverlayOnAndroid11() {
        val answers = mutableListOf<Boolean>()
        var prompt by mutableStateOf(PageCapture.Prompt(MediaCaptureType.Camera, null, DialogAnswer(false) { answers += it }))
        val window = showPrompt { prompt }
        composeRule.focus(window(), true)
        ShadowSystemClock.advanceBy(Duration.ofMillis(PROMPT_DELAY_MILLIS))
        composeRule.tap(window(), "Allow", obscured = true)
        assertEquals("a tap through an overlay doesn't allow", emptyList<Boolean>(), answers)
        composeRule.saidWhyTheTapWasDropped()
        composeRule.tap(window(), "Allow", obscured = false)
        assertEquals(listOf(true), answers)
        prompt = PageCapture.Prompt(MediaCaptureType.Microphone, null, DialogAnswer(false) { answers += it })
        composeRule.waitForIdle()
        composeRule.tap(window(), "Don’t allow", obscured = true)
        assertEquals(listOf(true, false), answers)
    }

    /**
     * Android only: below 12, another app's window over the question's words but away from Allow
     * drops the tap too, since it could hide what Allow allows. Why shows in the question's own
     * window, with no toast, whose window would itself be over the screen and drop the retry.
     */
    @Test
    @Config(sdk = [29, 30])
    fun testAllowDropsATapWithAnOverlayElsewhereOnAndroid11() {
        val answers = mutableListOf<Boolean>()
        val window = showPrompt { PageCapture.Prompt(MediaCaptureType.Camera, null, DialogAnswer(false) { answers += it }) }
        composeRule.focus(window(), true)
        ShadowSystemClock.advanceBy(Duration.ofMillis(PROMPT_DELAY_MILLIS))
        composeRule.tap(window(), "Allow", obscured = true, overlay = MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
        assertEquals("a tap with an overlay elsewhere doesn't allow", emptyList<Boolean>(), answers)
        composeRule.saidWhyTheTapWasDropped()
        composeRule.tap(window(), "Allow", obscured = true, overlay = MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
        assertEquals("nor a second while it's still there", emptyList<Boolean>(), answers)
        composeRule.tap(window(), "Allow", obscured = false)
        assertEquals("the retry with nothing on top, at once", listOf(true), answers)
        assertEquals(0, ShadowToast.shownToastCount())
    }

    /** A tap outside the capture question, where a double tap's second can land, leaves it up and unanswered. */
    @Test
    fun testATapOutsideTheCaptureQuestionLeavesItUp() {
        val answers = mutableListOf<Boolean>()
        val prompt = PageCapture.Prompt(MediaCaptureType.Camera, null, DialogAnswer(false) { answers += it })
        showPrompt { prompt }
        val dialog = ShadowDialog.getLatestDialog()
        val start = SystemClock.uptimeMillis()
        // Above and left of the question, wherever its window ends.
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, -1f, -1f, 0)
            composeRule.runOnUiThread { dialog.dispatchTouchEvent(event) }
            event.recycle()
        }
        composeRule.waitForIdle()
        assertEquals(emptyList<Boolean>(), answers)
        composeRule.onNodeWithText("Allow").assertIsDisplayed()
    }

    /** Android only: a go-ahead counts once its window has focus and has waited since it showed or last took focus. */
    @Test
    fun testAGoAheadCountsAfterTheWaitWithFocus() {
        assertFalse("just shown", goAheadCounts(focused = true, sinceMillis = 1_000, nowMillis = 1_000))
        assertFalse("a moment short", goAheadCounts(focused = true, sinceMillis = 1_000, nowMillis = 1_000 + PROMPT_DELAY_MILLIS - 1))
        assertTrue("waited", goAheadCounts(focused = true, sinceMillis = 1_000, nowMillis = 1_000 + PROMPT_DELAY_MILLIS))
        assertFalse("waited, but another window has the focus", goAheadCounts(focused = false, sinceMillis = 1_000, nowMillis = 100_000))
    }

    /**
     * Android only: a page's alert over the capture question, closed again, then a double tap: the second tap
     * must not land on Allow, since Allow's wait starts over as its window takes focus back.
     */
    @Test
    fun testAllowWaitsAgainOnceItsWindowTakesFocusBack() {
        val answers = mutableListOf<Boolean>()
        val prompt = PageCapture.Prompt(MediaCaptureType.Camera, null, DialogAnswer(false) { answers += it })
        val window = showPrompt { prompt }
        ShadowSystemClock.advanceBy(Duration.ofMillis(PROMPT_DELAY_MILLIS))
        composeRule.onNodeWithText("Allow").performClick()
        assertEquals("Allow does nothing while its window has no focus", emptyList<Boolean>(), answers)

        composeRule.focus(window(), true)
        ShadowSystemClock.advanceBy(Duration.ofMillis(PROMPT_DELAY_MILLIS))
        composeRule.focus(window(), false)
        composeRule.onNodeWithText("Allow").performClick()
        assertEquals("Allow does nothing while a page's alert has the focus", emptyList<Boolean>(), answers)
        composeRule.focus(window(), true)
        composeRule.onNodeWithText("Allow").performClick()
        assertEquals("The window just took focus back", emptyList<Boolean>(), answers)
        ShadowSystemClock.advanceBy(Duration.ofMillis(PROMPT_DELAY_MILLIS))
        composeRule.onNodeWithText("Allow").performClick()
        assertEquals(listOf(true), answers)
    }

    /** Shows the capture question for [prompt] and returns its dialog's root view, as of the last composition. */
    private fun showPrompt(prompt: () -> PageCapture.Prompt): () -> View {
        var window: View? = null
        show {
            val shown = prompt()
            CapturePromptDialog(capturePromptTitle(shown, "Recipe Box"), { window = LocalView.current.rootView }, shown.answer::invoke)
        }
        composeRule.waitForIdle()
        return { window!! }
    }
}

/** Robolectric has no window manager to move focus, so [window]'s ViewRootImpl is told what it would be told. */
internal fun ComposeTestRule.focus(window: View, focused: Boolean) {
    runOnUiThread {
        val root = ReflectionHelpers.callInstanceMethod<Any>(window, "getViewRootImpl")
        (Shadow.extract<Any>(root) as ShadowViewRootImpl).callWindowFocusChanged(focused)
    }
    waitForIdle()
}

/**
 * A finger's tap at [label]'s middle, sent to [root] as Android sends one, through another app's
 * overlay when [obscured], or with one elsewhere on the screen when [overlay] is
 * FLAG_WINDOW_IS_PARTIALLY_OBSCURED.
 */
/** A guarded button dropped a tap and says why in its own window, with no toast ([OverlayGuard.Reason]). */
internal fun ComposeTestRule.saidWhyTheTapWasDropped() {
    onNodeWithText(RuntimeEnvironment.getApplication().getString(R.string.page_obscured_tap)).assertExists()
    assertEquals("no toast", 0, ShadowToast.shownToastCount())
}

internal fun ComposeTestRule.tap(root: View, label: String, obscured: Boolean, overlay: Int = MotionEvent.FLAG_WINDOW_IS_OBSCURED) {
    val at = onNodeWithText(label).fetchSemanticsNode().boundsInWindow.center
    val start = SystemClock.uptimeMillis()
    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
        val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
        val coords = MotionEvent.PointerCoords().apply { x = at.x; y = at.y; pressure = 1f; size = 1f }
        val event = MotionEvent.obtain(
            start, SystemClock.uptimeMillis(), action, 1, arrayOf(pointer), arrayOf(coords), 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, if (obscured) overlay else 0,
        )
        runOnUiThread { root.dispatchTouchEvent(event) }
        event.recycle()
    }
    waitForIdle()
}
