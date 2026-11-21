package com.snowyghost.ovenlight

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The welcome scene end to end, in Ovenlight itself on a fresh install (PullHomeTests on
 * iPhone): Join with invite stays the first button, Set up my computer opens and copies its
 * address, and Close goes back to the same welcome, with nothing turned on.
 */
@RunWith(AndroidJUnit4::class)
class SetUpComputerSceneTests {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    /** Unlocks as a fingerprint would. */
    private val fingerprint = object : Authenticator {
        override suspend fun authenticate() = Authenticator.Result.Success
    }

    /** The welcome's three buttons, top to bottom, each under the one before. */
    private fun assertWelcomeOrder() {
        val join = composeRule.onNodeWithText(ConnectionCopy.joinWithInvite).assertIsDisplayed().getUnclippedBoundsInRoot()
        val own = composeRule.onNodeWithText("Use my own computers").assertIsDisplayed().getUnclippedBoundsInRoot()
        val setUp = composeRule.onNodeWithText(LauncherWelcome.setUp).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("Join with invite first, then Use my own computers, then Set up my computer", join.bottom <= own.top && own.bottom <= setUp.top)
    }

    @Test
    fun testSetUpMyComputerOpensFromTheWelcomeAndCloses() {
        runBlocking { OvenlightApp.model.lock.unlock(fingerprint) }
        assertWelcomeOrder()
        composeRule.onNodeWithText(LauncherWelcome.setUp).performClick()
        composeRule.onNodeWithText(SetUpComputer.title).assertIsDisplayed()
        composeRule.onNodeWithText(SetUpComputer.copyAddress).performScrollTo().performClick()
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        waitFor("the address on the clipboard") { onMain { clipboard.primaryClip?.getItemAt(0)?.text?.toString() } == AppLinks.setUp }
        composeRule.onNodeWithContentDescription("Close").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(SetUpComputer.title).assertDoesNotExist()
        assertTrue("nothing turned on", onMain { !OvenlightApp.model.nodes.ownerEnabled.value })
        assertWelcomeOrder()
    }
}
