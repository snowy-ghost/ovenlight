package com.snowyghost.ovenlight

import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.URI
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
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

    // Both carry the free month, as Play's plans do.
    private val plans = listOf(PilotLightPlan("monthly", "$4.99", "P1M", "P1M", "month-trial"), PilotLightPlan("yearly", "$39.99", "P1Y", "P1M", "year-trial"))
    // The owner's only computer refused an earlier purchase, and the week has misses: the stopped line and the Missed row make the page its longest.
    private val misses = listOf(
        PilotLightStatus.AppCounts("budget", old = 2),
        PilotLightStatus.AppCounts("chores", waits = listOf(PilotLightStatus.AppCounts.Wait("Sam", 720))),
        PilotLightStatus.AppCounts("recipes", refused = 3),
    )
    private val refused = PilotLightScreenState(
        plans = plans, appsOn = { listOf("Budget", "Chores", "Recipes") }, name = { slug, _ -> slug.replaceFirstChar { it.uppercase() } },
        computers = mapOf("riley-mac.tail1.ts.net" to PilotLightComputer.Status(PilotLightStatus(refused = true, proof = "play:earlier", computer = "Riley’s MacBook", apps = misses, answered = Instant.now()))),
    )
    private val found = WebApp(name = "Chores", startURL = URI("https://chores.tail0000.ts.net/"), discovered = true)
    private val signedIn = LauncherState(
        ownerEnabled = true, ownerState = NodeState.Ready, signedInBefore = true,
        ownerStatus = TailnetStatus.decode(status("Running", self = """"Self":{"HostName":"phone","UserID":1},""")),
    )

    /** Within its own window, a dialog's or a sheet's included, unscrolled: in px. */
    private fun assertInside(node: SemanticsNodeInteraction, what: String) {
        val layout = node.fetchSemanticsNode().layoutInfo.coordinates
        val top = layout.positionInRoot().y
        val root = layout.findRootCoordinates().size.height
        assertTrue("$what ends at ${top + layout.size.height} px, past $root", top >= 0 && top + layout.size.height <= root)
    }

    private fun assertInside(text: String, unmerged: Boolean = false) =
        assertInside(composeRule.onNodeWithText(text, useUnmergedTree = unmerged), text)

    /**
     * The paid screen, for an owner whose only computer refused an earlier purchase and whose week
     * has misses: the line that it renews with the free month's dates and what a cancel and a
     * refund leave, directly above the plans, then Try it free and the links under it, unscrolled.
     * The reasons, the stopped line under them and the Missed row with its fact come up above the
     * pinned words with a short scroll. With no computer line,
     * the plain page shows all four reasons above the pinned plans unscrolled. The lines for a
     * computer past its subscription's limit, and for one support closed the subscription to, fit
     * the same way.
     */
    @Test
    fun testThePlansFitWithAStoppedComputerAndMisses() {
        var state by mutableStateOf(refused.copy(computers = emptyMap()))
        composeRule.setContent { Looked(Look.Light) { PilotLightScreen(state, onBack = {}) } }
        val plain = composeRule.onNodeWithText("First payment on", substring = true).getUnclippedBoundsInRoot()
        val last = composeRule.onNodeWithText(PilotLightCopy.pitch.last().second, substring = true)
        assertInside(last, "the last reason")
        assertTrue("the last reason ends at ${last.getUnclippedBoundsInRoot().bottom}, the renewal words start at ${plain.top}", last.getUnclippedBoundsInRoot().bottom <= plain.top)
        val full = refused.copy(computers = refused.computers.mapValues { (_, computer) -> PilotLightComputer.Status((computer as PilotLightComputer.Status).status.copy(refusedFor = PilotLightStatus.RefusedFor.TooManyConnectors)) })
        val closed = refused.copy(computers = refused.computers.mapValues { (_, computer) -> PilotLightComputer.Status((computer as PilotLightComputer.Status).status.copy(refusedFor = PilotLightStatus.RefusedFor.Closed)) })
        val pages = listOf(PilotLightCopy.stoppedRest(many = false, boughtHere = false) to refused, PilotLightCopy.noPlace(many = false) to full, PilotLightCopy.closed(many = false) to closed)
        // Each unscrolled first, then each scrolled.
        for ((line, each) in pages) {
            state = each
            composeRule.waitForIdle()
            for (text in listOf(PilotLightCopy.TRY_FREE, PilotLightCopy.REFUND_TERMS, PilotLightCopy.RESTORE, "Privacy policy")) assertInside(text)
            val dates = composeRule.onNodeWithText("First payment on", substring = true)
            assertInside(dates, "the free month's dates")
            val monthly = composeRule.onNodeWithText("Monthly").getUnclippedBoundsInRoot()
            val refunds = composeRule.onNodeWithText(PilotLightCopy.REFUND_TERMS).getUnclippedBoundsInRoot()
            assertTrue("the dates end above the refund terms", dates.getUnclippedBoundsInRoot().bottom <= refunds.top)
            assertTrue("the refund terms end at ${refunds.bottom}, Monthly starts at ${monthly.top}", refunds.bottom <= monthly.top)
        }
        for ((line, each) in pages) {
            state = each
            composeRule.waitForIdle()
            val words = composeRule.onNodeWithText("First payment on", substring = true).getUnclippedBoundsInRoot()
            for (text in listOf(PilotLightCopy.pitch.last().second, "Pilot Light is off for your computer. $line", "Sam waited 12 minutes to join Chores.")) {
                val shown = composeRule.onNodeWithText(text, substring = true).performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
                assertTrue("$text ends at ${shown.bottom}, the renewal words start at ${words.top}", shown.bottom <= words.top)
            }
            composeRule.onNodeWithText(PilotLightCopy.MISSED).assertHasClickAction()
        }
    }

    /**
     * Each of the plans page's update lines, for each kind and opening and both kinds at once,
     * leaves the top of the page as it is with no line: the last reason ends where it does
     * without one, above the pinned plans, unscrolled. Each shows one line, both kinds' included.
     */
    @Test
    fun testThePlansFitWithAComputerThatNeedsTheUpdate() {
        val working = PilotLightComputer.Status(PilotLightStatus(active = true, answered = Instant.now()))
        val updates = PilotLightComputer.TooOld(updatesItself = true)
        val installs = PilotLightComputer.TooOld(updatesItself = false)
        var state by mutableStateOf(PilotLightScreenState(plans = plans))
        composeRule.setContent { Looked(Look.Light) { PilotLightScreen(state, onBack = {}) } }
        val reason = composeRule.onNodeWithText(PilotLightCopy.pitch.last().second, substring = true)
        val plain = reason.getUnclippedBoundsInRoot().bottom
        val owners = listOf(true, false).flatMap { kind ->
            val old = PilotLightComputer.TooOld(kind)
            listOf(listOf(old), listOf(old, working), listOf(old, old, working), listOf(old, old))
        } + listOf(listOf(updates, installs, working))
        for (computers in owners) {
            val hosts = computers.mapIndexed { index, computer -> "c$index.tail1.ts.net" to computer }.toMap()
            state = PilotLightScreenState(plans = plans, computers = hosts, owned = hosts.keys)
            composeRule.waitForIdle()
            val words = composeRule.onNodeWithText("First payment on", substring = true).getUnclippedBoundsInRoot()
            assertInside(reason, "the last reason")
            assertEquals("the last reason for $computers", plain, reason.getUnclippedBoundsInRoot().bottom)
            assertTrue("the last reason ends at $plain, the renewal words start at ${words.top}", plain <= words.top)
            assertEquals("update lines for $computers", 1, composeRule.onAllNodesWithText("Pilot Light starts", substring = true).fetchSemanticsNodes().size)
        }
    }

    /**
     * The setup sheet signed in: the third step's number clears the fold; arrived, Open is in
     * view. At the largest text the bar ends the scroll, and a scroll reaches each button, the
     * paid screen's too, and so it does in landscape, too short for a pinned bar. Then each other
     * screen's primary action, unscrolled.
     */
    @Test
    fun testEachScreensActionFitsASmallPhone() {
        var paid by mutableStateOf(false)
        var state by mutableStateOf(signedIn)
        var fontScale by mutableStateOf(1f)
        var landscape by mutableStateOf(false)
        var screen by mutableStateOf<(@Composable () -> Unit)?>(null)
        composeRule.setContent {
            Looked(Look.Light) {
                val upright = LocalWindowInfo.current
                val density = LocalDensity.current.density
                val window = if (!landscape) upright else object : WindowInfo {
                    override val isWindowFocused get() = upright.isWindowFocused
                    override val containerSize get() = IntSize((800 * density).toInt(), (360 * density).toInt())
                }
                CompositionLocalProvider(LocalDensity provides Density(density, fontScale), LocalWindowInfo provides window) {
                    screen?.invoke() ?: if (paid) PilotLightScreen(refused, onBack = {}) else SetUpComputerScreen(state, onClose = {})
                }
            }
        }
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
        fontScale = 1f
        landscape = false

        // Every other screen's primary action, with what to tap first to bring it up.
        val book = AdminApp("book-club", "Book Club", "https://book-club.tail1.ts.net/", online = true, shareable = true, guests = 2)
        val sharing = SharingState(MutableStateFlow(listOf(OwnerSharing.Machine("book-club.tail1.ts.net", listOf(book)))))
        val invite = AdminInvite("i9", "Jo", "p9", "book-club", AdminInvite.sent, expires = Instant.now().plusSeconds(7 * 86_400))
        val launcher = signedIn.copy(ownerLooked = true)
        val lockedOut = TailnetStatus.decode("""{"BackendState":"Running","Health":["Locked out. For more, see https://tailscale.com/s/locked-out"]}""")
        val mac = PilotLightStatus(active = true, computer = "Riley’s MacBook", sleepAlert = SleepAlert(on = true, quiet = QuietHours.NIGHT), checkedIn = Instant.now(), answered = Instant.now())
        val screens: List<Triple<@Composable () -> Unit, String?, List<SemanticsMatcher>>> = listOf(
            Triple({ JoinFlowScreen(JoinRequest(), JoinState(canScan = true), onClose = {}) }, null, listOf(hasText("Paste"), hasText("Scan invite code"), hasSetTextAction())),
            Triple({ LockScreen(isLocked = true, isAuthenticating = false, lastError = null, onUnlock = {}) }, null, listOf(hasText("Unlock"))),
            Triple({ LauncherView(LauncherState()) }, null, listOf(hasText(ConnectionCopy.joinWithInvite), hasText(LauncherWelcome.connect))),
            Triple(
                {
                    val composer = remember { InviteComposer(sharing.machines.value.single(), book).apply { result = AdminShareResult(invite, link = "https://ovenlight.app/join#v=1&key=tskey-auth-k1&owner=Riley&app=book-club&invite=i9&host=book-club.tail1.ts.net&to=Jo") } }
                    InviteComposerDialog(composer, sharing, rememberCoroutineScope(), onDismiss = {})
                },
                null, listOf(hasText("Send invite"), hasText("Copy link")),
            ),
            Triple({ LauncherView(launcher.copy(ownerState = NodeState.Idle, signedInBefore = false, ownerStatus = null)) }, null, listOf(hasText("Connect"))),
            Triple({ LauncherView(launcher.copy(ownerState = NodeState.Failed(ConnectionCopy.couldNotStart))) }, null, listOf(hasText("Try again"))),
            Triple({ LauncherView(launcher.copy(ownerStatus = lockedOut)) }, null, listOf(hasText("Try again"))),
            Triple({ LauncherView(launcher.copy(ownerState = NodeState.AwaitingApproval)) }, null, listOf(hasText("Open Machines page"))),
            Triple(
                { PilotLightScreen(PilotLightScreenState(active = true, boughtHere = true, willAutoRenew = true, computers = mapOf("riley-mac.tail1.ts.net" to PilotLightComputer.Status(mac)), manage = {}), onBack = {}) },
                PilotLightCopy.SLEEP_ALERT, listOf(hasText("Alert me when", substring = true)),
            ),
            Triple({ SharingScreen(sharing.copy(isAvailable = false, notConnected = NotConnectedStep.TryAgain), SharingPlace(SharingPage.List), onClose = {}, scope = rememberCoroutineScope()) }, null, listOf(hasText("Try again"))),
            Triple({ AddAppDialog(ownerSuffix = "tail1.ts.net", ownerState = NodeState.Ready, add = {}, present = {}, onClose = {}) }, null, listOf(hasText("Add"))),
        )
        for ((content, tap, actions) in screens) {
            screen = content
            composeRule.waitForIdle()
            tap?.let { composeRule.onNodeWithText(it).performScrollTo().performClick() }
            composeRule.waitForIdle()
            for (action in actions) assertInside(composeRule.onNode(action), action.description)
        }
    }

    /**
     * Android only: with the line that Android's unused-app pause would stop notifications, a
     * subscriber's page keeps Manage subscription in view under it, and Settings shows the line
     * and Open App info, for an owner and for a guest, unscrolled.
     */
    @Test
    fun testTheUnusedAppPauseLineLeavesEachScreenInView() {
        val mac = PilotLightStatus(active = true, computer = "Riley’s MacBook", sleepAlert = SleepAlert(on = true, quiet = QuietHours.NIGHT), checkedIn = Instant.now(), answered = Instant.now())
        val subscriber = PilotLightScreenState(active = true, boughtHere = true, unusedAppPause = true, computers = mapOf("riley-mac.tail1.ts.net" to PilotLightComputer.Status(mac)), manage = {})
        var screen by mutableStateOf<@Composable () -> Unit>({ PilotLightScreen(subscriber, onBack = {}) })
        composeRule.setContent { Looked(Look.Light) { screen() } }
        for (text in listOf(UnusedAppPause.Line.Owner.text(), UnusedAppPause.TURN_OFF, PilotLightCopy.MANAGE)) assertInside(text)
        val owner = SettingsState(owner = OwnerSettings(NodeState.Ready, deviceName = "pixel-9"), pilotLightOn = true, unusedAppPause = true)
        val guest = SettingsState(shared = listOf(sharedOwner("riley", "Riley", "Recipe Box")), appNotificationsShow = true, unusedAppPause = true)
        for ((state, line) in listOf(owner to UnusedAppPause.Line.Owner, guest to UnusedAppPause.Line.Guest)) {
            screen = { SettingsScreen(state, onClose = {}) }
            composeRule.waitForIdle()
            for (text in listOf(line.text(), UnusedAppPause.TURN_OFF)) assertInside(text)
        }
    }

    /** Android only: the lock screen's name grows as Compose scales text, to at most 66 dp, so it stays on one line. */
    @Test
    fun testTheNameStopsGrowingAtSixtySixDp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for ((scale, dp) in listOf(1f to 44f, 1.8f to 47.84f, 2f to 50.4f, 2.5f to 66f)) {
            val density = Density(context.createConfigurationContext(Configuration(context.resources.configuration).apply { fontScale = scale }))
            assertEquals("at font scale $scale", dp, with(density) { wordmarkSize(density).toDp().value }, 0.05f)
        }
    }

    /** In a window really 800 x 360, too short to pin the bar, a scroll reaches each button and leaves it clear of the top bar. */
    @Test
    @Config(qualifiers = "w800dp-h360dp")
    fun testALandscapeWindowReachesEachButtonBelowTheBar() {
        var paid by mutableStateOf(false)
        composeRule.setContent {
            Looked(Look.Light) {
                if (paid) PilotLightScreen(refused, onBack = {}) else SetUpComputerScreen(signedIn.copy(apps = listOf(found)), onClose = {})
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
