package com.snowyghost.ovenlight

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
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
        composeRule.onNodeWithText(SetUpComputer.signedIn).scrolledTo().assertIsDisplayed()
        composeRule.onNodeWithText(SetUpComputer.arrived("Chores")).scrolledTo().assertIsDisplayed()
        composeRule.saveShot("android-setup-sheet-arrived")
        composeRule.onNodeWithText(SetUpComputer.open("Chores")).scrolledTo().performClick()
        assertEquals(listOf(chores), opened)
    }

    /** Scrolled into view where the sheet scrolls: on a tall phone, with Open pinned, it shows whole. */
    private fun SemanticsNodeInteraction.scrolledTo() = apply { if (hasAnyAncestor(hasScrollAction()).matches(fetchSemanticsNode())) performScrollTo() }

    /**
     * The first run's screens as Connect my computer's sign-in goes, in every look, saved for the
     * design pass: the welcome idle, starting, slow and failed, step 2 before and after, the
     * Finding and Signed In cards, and Pilot Light's paid and subscriber's screens. Signed in with
     * nothing published yet, the launcher shows the Signed In card.
     */
    @Test
    fun testTheFirstRunScreens() {
        val look = mutableStateOf(Look.Light)
        var screen by mutableStateOf<@Composable () -> Unit>({})
        composeRule.setContent { Looked(look.value) { screen() } }
        val account = TailnetStatus.decode(status("Running", self = """"Self":{"HostName":"phone","UserID":1},"""))
        fun shoot(name: String, scrollTo: String? = null, content: @Composable () -> Unit) {
            screen = content
            composeRule.inEveryLook(look) {
                scrollTo?.let { composeRule.onNodeWithText(it).performScrollTo() }
                composeRule.saveShot("$name-${look.value.name.lowercase()}")
            }
        }
        fun welcome(stage: NodeManager.SignInStage): LauncherState {
            val tapped = stage != NodeManager.SignInStage.None
            return LauncherState(ownerEnabled = tapped, ownerState = if (tapped) NodeState.Starting else NodeState.Idle, signInStage = stage)
        }
        shoot("welcome-idle") { LauncherView(welcome(NodeManager.SignInStage.None)) }
        shoot("welcome-starting") { LauncherView(welcome(NodeManager.SignInStage.Starting)) }
        shoot("welcome-slow") { LauncherView(welcome(NodeManager.SignInStage.Slow)) }
        shoot("welcome-failed") { LauncherView(welcome(NodeManager.SignInStage.Failed)) }
        shoot("setup-step2-idle", scrollTo = "Sign in") { SetUpComputerScreen(LauncherState(), onClose = {}) }
        shoot("setup-step2-signed-in", scrollTo = "Use a different account") {
            SetUpComputerScreen(LauncherState(ownerEnabled = true, ownerState = NodeState.Ready, ownerStatus = account), onClose = {})
        }
        shoot("launcher-finding-card") { LauncherView(LauncherState(ownerEnabled = true, ownerState = NodeState.Connecting, signedInBefore = true)) }
        val signedIn = LauncherState(ownerEnabled = true, ownerState = NodeState.Ready, ownerStatus = account, ownerLooked = true)
        shoot("launcher-signed-in-card") { LauncherView(signedIn) }
        val plans = listOf(PilotLightPlan("monthly", "$4.99", "P1M", "P1M", "month-trial"), PilotLightPlan("yearly", "$39.99", "P1Y", "P1M", "year-trial"))
        shoot("pilot-light-paid") { PilotLightScreen(PilotLightScreenState(plans = plans), onBack = {}) }
        shoot("pilot-light-paid-rows", scrollTo = PilotLightCopy.FOOTNOTE) { PilotLightScreen(PilotLightScreenState(plans = plans), onBack = {}) }
        shoot("pilot-light-subscriber", scrollTo = PilotLightCopy.HOW_IT_WORKS) { PilotLightScreen(PilotLightScreenState(active = true, boughtHere = true, willAutoRenew = true), onBack = {}) }

        // The sign-in from the welcome, as NodeManager.signIn reports it, ends on the Signed In card.
        look.value = Look.Light
        var state by mutableStateOf(welcome(NodeManager.SignInStage.Starting))
        screen = { LauncherView(state) }
        composeRule.onNodeWithText(LauncherWelcome.starting).assertIsDisplayed()
        state = state.copy(ownerState = NodeState.NeedsLogin(URI("https://login.tailscale.com/a/abc")), signInStage = NodeManager.SignInStage.PageOpen)
        composeRule.onNodeWithText(LauncherWelcome.title).assertIsDisplayed()
        state = signedIn
        composeRule.onNodeWithText(LauncherWelcome.title).assertDoesNotExist()
        composeRule.onNodeWithText("You’re signed in").assertIsDisplayed()
        composeRule.onNodeWithText("Signed in as riley@example.com").assertIsDisplayed()
    }

    @Test
    fun testShareShowsTheCommandOnADevice() {
        composeRule.setContent { Looked(Look.Light) { ShareSetUpScreen("Budget", "budget", onClose = {}) } }
        composeRule.onNodeWithText("Share Budget").assertIsDisplayed()
        composeRule.onNodeWithText("ovenlight share budget").assertIsDisplayed()
        composeRule.saveShot("android-setup-share")
    }
}
