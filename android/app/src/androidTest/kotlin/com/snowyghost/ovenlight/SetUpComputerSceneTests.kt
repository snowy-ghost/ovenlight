package com.snowyghost.ovenlight

import android.accessibilityservice.AccessibilityService
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The welcome scene end to end, in Ovenlight itself on a fresh install (PullHomeTests on
 * iPhone): Join with invite stays the first button, Set up my computer opens, and Close goes
 * back to the same welcome, with nothing turned on. Connect my computer opens Tailscale's
 * sign-in in one tap, and Back from it ends the attempt. Each test ends with owner mode turned
 * off, so the next one starts at the welcome whatever the last one left. What Copy puts on the
 * clipboard is SetUpComputerTests' to check.
 */
@RunWith(AndroidJUnit4::class)
class SetUpComputerSceneTests {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    /** Unlocks as a fingerprint would. */
    private val fingerprint = object : Authenticator {
        override suspend fun authenticate() = Authenticator.Result.Success
    }

    /** The rule has launched Ovenlight, which shows nothing until WebView is set up. */
    @Before
    fun setUp() {
        webViewReady()
    }

    /** The welcome's two buttons and its link line, top to bottom, each under the one before. */
    private fun assertWelcomeOrder() {
        val join = composeRule.onNodeWithText(ConnectionCopy.joinWithInvite).assertIsDisplayed().getUnclippedBoundsInRoot()
        val connect = composeRule.onNodeWithText(LauncherWelcome.connect).assertIsDisplayed().getUnclippedBoundsInRoot()
        val setUp = composeRule.onNodeWithContentDescription(LauncherWelcome.setUpSpoken).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("Join with invite first, then Connect my computer, then the way to set up", join.bottom <= connect.top && connect.bottom <= setUp.top)
    }

    @Test
    fun testSetUpMyComputerOpensFromTheWelcomeAndCloses() {
        runBlocking { OvenlightApp.model.lock.unlock(fingerprint) }
        assertWelcomeOrder()
        composeRule.onNodeWithContentDescription(LauncherWelcome.setUpSpoken).performClick()
        composeRule.onNodeWithText(SetUpComputer.title).assertIsDisplayed()
        composeRule.onNodeWithText("ovenlight.app/start").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Close").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(SetUpComputer.title).assertDoesNotExist()
        assertTrue("nothing turned on", onMain { !OvenlightApp.model.nodes.ownerEnabled.value })
        assertWelcomeOrder()
    }

    /**
     * One tap on Connect my computer, and Tailscale's sign-in page is what opens next. Back goes
     * from the tab as a person's would, and the attempt ends with Ovenlight in front and nothing
     * open. Whether owner mode goes off then depends on whether the browser answered in time to
     * keep Ovenlight alive behind the tab, which a device can't promise:
     * NodeManagerTests.testAClosedPageUndoesOwnerModeOnlyWhenKeptAlive covers both endings.
     */
    @Test
    fun testConnectMyComputerOpensTheSignInInOneTap() {
        runBlocking { OvenlightApp.model.lock.unlock(fingerprint) }
        assertWelcomeOrder()
        composeRule.onNodeWithText(LauncherWelcome.connect).performClick()
        waitFor("Tailscale's sign-in page", millis = 45_000) {
            onMain { OvenlightApp.model.openTab is RootSheet.Login } && composeRule.activityRule.scenario.steadyState() == Lifecycle.State.CREATED
        }
        assertTrue("the tap turned owner mode on", onMain { OvenlightApp.model.nodes.ownerEnabled.value })
        InstrumentationRegistry.getInstrumentation().uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        // Kept alive, the attempt ends after the node's next SIGN_IN_CLOSE_POLLS polls, about a second apart.
        waitFor("the attempt over, with Ovenlight in front and nothing open", millis = 20_000) {
            composeRule.activityRule.scenario.steadyState() == Lifecycle.State.RESUMED &&
                onMain { OvenlightApp.model.run { openTab == null && router.sheet.value == null && !nodes.signInPending } }
        }
    }

    /** Owner mode off for the next test, as Settings' Stop using my own computers turns it off, whether this one passed or not. */
    @After
    fun turnOwnerModeOff() {
        val nodes = OvenlightApp.model.nodes
        if (onMain { nodes.ownerEnabled.value }) runBlocking(Dispatchers.Main) { nodes.disableOwner() }
    }
}
