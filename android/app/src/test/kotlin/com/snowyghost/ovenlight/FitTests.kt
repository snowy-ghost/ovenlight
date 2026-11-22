package com.snowyghost.ovenlight

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.URI
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * What each screen must show without a scroll on the smallest phone the fit pass designs for,
 * 360 x 800 less its status and navigation bars, which Robolectric draws neither of.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h744dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FitTests {
    @get:Rule
    val composeRule = createComposeRule()

    private val plans = listOf(PilotLightPlan("yearly", "$39.99", "P1Y", "P1M", "year-trial"), PilotLightPlan("monthly", "$4.99", "P1M", null, "month"))
    private val found = WebApp(name = "Chores", startURL = URI("https://chores.tail0000.ts.net/"), discovered = true)
    private val signedIn = LauncherState(
        ownerEnabled = true, ownerState = NodeState.Ready, signedInBefore = true,
        ownerStatus = TailnetStatus.decode(status("Running", self = """"Self":{"HostName":"phone","UserID":1},""")),
    )

    private fun show(fontScale: Float = 1f, content: @Composable () -> Unit) = composeRule.setContent {
        Looked(Look.Light) {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale), content = content)
        }
    }

    private fun assertInside(node: SemanticsNodeInteraction, what: String) {
        val root = composeRule.onRoot().getUnclippedBoundsInRoot()
        val bounds = node.getUnclippedBoundsInRoot()
        assertTrue("$what ends at ${bounds.bottom}, past $root", bounds.top >= root.top && bounds.bottom <= root.bottom)
    }

    private fun assertInside(text: String, unmerged: Boolean = false) =
        assertInside(composeRule.onNodeWithText(text, useUnmergedTree = unmerged), text)

    /** The plans, Try it free, the line that it renews and the links under them, with the pitch's last row clear of them. */
    @Test
    fun testThePaidScreenShowsItsOfferWithoutAScroll() {
        show { PilotLightScreen(PilotLightScreenState(plans = plans), onBack = {}) }
        for (text in listOf(PilotLightCopy.TRY_FREE, PilotLightCopy.RENEWS, PilotLightCopy.RESTORE, "Privacy policy")) assertInside(text)
        val row = composeRule.onNodeWithText(PilotLightCopy.pitch.last().second).getUnclippedBoundsInRoot()
        val yearly = composeRule.onNodeWithText("Yearly").getUnclippedBoundsInRoot()
        assertTrue("the offline row ends at ${row.bottom}, Yearly starts at ${yearly.top}", row.bottom + 16.dp <= yearly.top)
    }

    /** Signed in, the third step's number clears the fold; arrived, Open is in view. */
    @Test
    fun testTheSetupSheetShowsItsLastStepAndOpenWithoutAScroll() {
        var state by mutableStateOf(signedIn)
        show { SetUpComputerScreen(state, onClose = {}) }
        assertInside(SetUpComputer.step(3), unmerged = true)
        state = signedIn.copy(apps = listOf(found))
        composeRule.waitForIdle()
        assertInside(SetUpComputer.open(found.name))
    }

    /** At the largest text the bar ends the scroll, and a scroll reaches its button. */
    @Test
    fun testAtTheLargestTextAScrollReachesTheButtons() {
        var paid by mutableStateOf(true)
        show(fontScale = 2f) {
            if (paid) PilotLightScreen(PilotLightScreenState(plans = plans), onBack = {}) else SetUpComputerScreen(signedIn.copy(apps = listOf(found)), onClose = {})
        }
        composeRule.onNodeWithText(PilotLightCopy.TRY_FREE).performScrollTo().assertIsDisplayed()
        paid = false
        composeRule.onNodeWithText(SetUpComputer.open(found.name)).performScrollTo().assertIsDisplayed()
    }
}
