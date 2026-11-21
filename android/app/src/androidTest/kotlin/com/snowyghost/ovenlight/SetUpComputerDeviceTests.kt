package com.snowyghost.ovenlight

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Set up my computer once an app has arrived, and Share's screen for an app that isn't
 * shareable, on a device. What they show is seeded into their state, since the real thing needs
 * a Tailscale account. `-e shots true` saves each screen for the design pass (see [saveShot]).
 */
@RunWith(AndroidJUnit4::class)
class SetUpComputerDeviceTests {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun testSetUpMyComputerShowsTheAppThatArrived() {
        val chores = WebApp(name = "Chores", startURL = URI("https://chores.tail0000.ts.net/"), discovered = true)
        val opened = mutableListOf<WebApp>()
        composeRule.setContent {
            Looked(Look.Light) {
                SetUpComputerScreen(LauncherState(apps = listOf(chores), ownerEnabled = true, ownerState = NodeState.Ready, open = { opened += it }), onClose = {})
            }
        }
        composeRule.onNodeWithText(SetUpComputer.signedIn).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(SetUpComputer.arrived("Chores")).performScrollTo().assertIsDisplayed()
        composeRule.saveShot("android-setup-sheet-arrived")
        composeRule.onNodeWithText(SetUpComputer.open("Chores")).performScrollTo().performClick()
        assertEquals(listOf(chores), opened)
    }

    @Test
    fun testShareShowsTheCommandOnADevice() {
        composeRule.setContent { Looked(Look.Light) { ShareSetUpScreen("Budget", "budget", onClose = {}) } }
        composeRule.onNodeWithText("Share Budget").assertIsDisplayed()
        composeRule.onNodeWithText("ovenlight share budget").assertIsDisplayed()
        composeRule.saveShot("android-setup-share")
    }
}
