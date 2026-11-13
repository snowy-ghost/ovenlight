package com.snowyghost.ovenlight

import android.Manifest
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.URI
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
import org.robolectric.shadows.ShadowSystemClock

/** The question before a share goes to someone else's app, which whatever app sent the share can time an overlay over. */
@RunWith(AndroidJUnit4::class)
class ShareConfirmationTests {
    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun grantOverlayHiding() {
        // The manifest's normal permission, which Robolectric doesn't grant by itself.
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
    }

    private fun guarded(): Boolean {
        val app = WebApp("Recipe Box", URI("https://recipebox.tail1.ts.net/"), membershipID = "m-Riley", sharedBy = "Riley")
        composeRule.setContent { ShareConfirmation(app, onDismiss = {}, onSend = {}) }
        val decor = (composeRule.onNodeWithText(ShareCopy.send).fetchSemanticsNode().root as ViewRootForTest).view.rootView
        return composeRule.runOnIdle { decor.filterTouchesWhenObscured }
    }

    @Test
    fun testTheConfirmationGuardsItsWindowFromOverlays() = assertTrue(guarded())

    /** Below 12, where the window takes taps through another app's overlay, Send alone drops one, and Don't send takes it. */
    @Test
    @Config(sdk = [30])
    fun testSendDropsATapThroughAnOverlayOnAndroid11() {
        val app = WebApp("Recipe Box", URI("https://recipebox.tail1.ts.net/"), membershipID = "m-Riley", sharedBy = "Riley")
        val answers = mutableListOf<String>()
        composeRule.setContent { ShareConfirmation(app, onDismiss = { answers += "dismiss" }, onSend = { answers += "send" }) }
        val decor = (composeRule.onNodeWithText(ShareCopy.send).fetchSemanticsNode().root as ViewRootForTest).view.rootView
        composeRule.focus(decor, true)
        ShadowSystemClock.advanceBy(Duration.ofMillis(PROMPT_DELAY_MILLIS))
        composeRule.tap(decor, ShareCopy.send, obscured = true)
        assertEquals("a tap through an overlay doesn't send", emptyList<String>(), answers)
        composeRule.saidWhyTheTapWasDropped()
        composeRule.tap(decor, ShareCopy.dontSend, obscured = true)
        composeRule.tap(decor, ShareCopy.send, obscured = false)
        assertEquals(listOf("dismiss", "send"), answers)
    }

    /**
     * Android only: any app can raise the picker with a share, so a tap meant for that app can't
     * land on Send: it takes none until its window has had the focus a moment.
     */
    @Test
    fun testSendTakesNoTapAsTheQuestionShows() {
        val app = WebApp("Recipe Box", URI("https://recipebox.tail1.ts.net/"), membershipID = "m-Riley", sharedBy = "Riley")
        var sent = 0
        composeRule.setContent { ShareConfirmation(app, onDismiss = {}, onSend = { sent++ }) }
        val decor = (composeRule.onNodeWithText(ShareCopy.send).fetchSemanticsNode().root as ViewRootForTest).view.rootView
        composeRule.focus(decor, true)
        composeRule.onNodeWithText(ShareCopy.send).performClick()
        assertEquals("a tap as it shows sends nothing", 0, sent)
        ShadowSystemClock.advanceBy(Duration.ofMillis(PROMPT_DELAY_MILLIS))
        composeRule.onNodeWithText(ShareCopy.send).performClick()
        assertEquals(1, sent)
    }

    /** As the join question: below 12 the guard would drop every tap under a screen-dimming app. */
    @Test
    @Config(sdk = [30])
    fun testTheConfirmationTakesTapsUnderADimmerOnAndroid11() = assertFalse(guarded())
}
