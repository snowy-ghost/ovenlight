package com.snowyghost.ovenlight

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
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

    private fun assertInside(node: SemanticsNodeInteraction, what: String) {
        val root = composeRule.onRoot().getUnclippedBoundsInRoot()
        val bounds = node.getUnclippedBoundsInRoot()
        assertTrue("$what ends at ${bounds.bottom}, past $root", bounds.top >= root.top && bounds.bottom <= root.bottom)
    }

    private fun assertInside(text: String, unmerged: Boolean = false) =
        assertInside(composeRule.onNodeWithText(text, useUnmergedTree = unmerged), text)

    /**
     * The paid screen: the plans, Try it free, the line that it renews and the links under them,
     * with the pitch's last row clear of them. The setup sheet signed in: the third step's number
     * clears the fold; arrived, Open is in view. At the largest text the bar ends the scroll, and
     * a scroll reaches each button, and so it does in landscape, too short for a pinned bar.
     */
    @Test
    fun testEachScreensActionFitsASmallPhone() {
        var paid by mutableStateOf(true)
        var state by mutableStateOf(signedIn)
        var fontScale by mutableStateOf(1f)
        var landscape by mutableStateOf(false)
        composeRule.setContent {
            Looked(Look.Light) {
                val upright = LocalWindowInfo.current
                val density = LocalDensity.current.density
                val window = if (!landscape) upright else object : WindowInfo {
                    override val isWindowFocused get() = upright.isWindowFocused
                    override val containerSize get() = IntSize((800 * density).toInt(), (360 * density).toInt())
                }
                CompositionLocalProvider(LocalDensity provides Density(density, fontScale), LocalWindowInfo provides window) {
                    if (paid) PilotLightScreen(PilotLightScreenState(plans = plans), onBack = {}) else SetUpComputerScreen(state, onClose = {})
                }
            }
        }
        for (text in listOf(PilotLightCopy.TRY_FREE, PilotLightCopy.RENEWS, PilotLightCopy.RESTORE, "Privacy policy")) assertInside(text)
        val row = composeRule.onNodeWithText(PilotLightCopy.pitch.last().second).getUnclippedBoundsInRoot()
        val yearly = composeRule.onNodeWithText("Yearly").getUnclippedBoundsInRoot()
        assertTrue("the offline row ends at ${row.bottom}, Yearly starts at ${yearly.top}", row.bottom + 16.dp <= yearly.top)

        paid = false
        composeRule.waitForIdle()
        assertInside(SetUpComputer.step(3), unmerged = true)
        state = signedIn.copy(apps = listOf(found))
        composeRule.waitForIdle()
        assertInside(SetUpComputer.open(found.name))

        for ((scale, sideways) in listOf(2f to false, 1f to true)) {
            fontScale = scale
            landscape = sideways
            paid = false
            assertEndsTheScroll(SetUpComputer.open(found.name))
            paid = true
            assertEndsTheScroll(PilotLightCopy.TRY_FREE)
        }
    }

    /** In a window really 800 x 360, too short to pin the bar, a scroll reaches each button and leaves it clear of the top bar. */
    @Test
    @Config(qualifiers = "w800dp-h360dp")
    fun testALandscapeWindowReachesEachButtonBelowTheBar() {
        var paid by mutableStateOf(false)
        composeRule.setContent {
            Looked(Look.Light) {
                if (paid) PilotLightScreen(PilotLightScreenState(plans = plans), onBack = {}) else SetUpComputerScreen(signedIn.copy(apps = listOf(found)), onClose = {})
            }
        }
        assertBelowTheBar(SetUpComputer.open(found.name), "Close")
        paid = true
        composeRule.waitForIdle()
        assertBelowTheBar(PilotLightCopy.TRY_FREE, "Back")
    }

    private fun assertBelowTheBar(text: String, barButton: String) {
        assertEndsTheScroll(text)
        val bar = composeRule.onNodeWithContentDescription(barButton).getUnclippedBoundsInRoot()
        val button = composeRule.onNodeWithText(text).getUnclippedBoundsInRoot()
        assertTrue("$text starts at ${button.top}, under the bar's $barButton to ${bar.bottom}", button.top >= bar.bottom)
        assertInside(composeRule.onNodeWithText(text), text)
    }

    private fun assertEndsTheScroll(text: String) {
        val button = composeRule.onNodeWithText(text)
        assertTrue("$text is in the scroll", hasAnyAncestor(hasScrollAction()).matches(button.fetchSemanticsNode()))
        button.performScrollTo().assertIsDisplayed()
    }
}
