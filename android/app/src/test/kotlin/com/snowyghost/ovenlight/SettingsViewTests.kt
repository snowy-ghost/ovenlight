package com.snowyghost.ovenlight

import android.content.Context
import android.view.View
import androidx.activity.OnBackPressedDispatcher
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.tooling.ComposeToolingApi
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.runtime.tooling.CompositionObserver
import androidx.compose.runtime.tooling.IdentifiableRecomposeScope
import androidx.compose.runtime.tooling.ObservableComposition
import androidx.compose.runtime.tooling.setObserver
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.Locale
import org.robolectric.annotation.GraphicsMode

/** Settings in each state it has, in light, dark and at twice the text size, with every tappable thing labeled. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w411dp-h891dp")
// Real drawing, which the icons need.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsViewTests {
    @get:Rule
    val composeRule = createComposeRule()

    private val look = mutableStateOf(Look.Light)
    private lateinit var back: OnBackPressedDispatcher

    private fun show(onClose: () -> Unit = {}, state: () -> SettingsState) {
        composeRule.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            Looked(look.value) { SettingsScreen(state(), onClose) }
        }
    }

    /** Runs [check] in each look, then the label checks on everything showing. */
    private fun inEveryLook(check: () -> Unit) = composeRule.inEveryLook(look) { check(); composeRule.checkAccessibility() }

    /** Scrolled to, so it's on screen at any text size. */
    private fun row(text: String, substring: Boolean = false): SemanticsNodeInteraction =
        composeRule.onNodeWithText(text, substring = substring).performScrollTo()

    private fun assertShows(vararg texts: String) = texts.forEach { row(it).assertIsDisplayed() }

    /** The lock row's choice, which TalkBack reads as its state (testTheLockRowIsNamedWithItsChoiceAsTheValue). */
    private fun assertLockChoice(label: String) = assertEquals(
        label, composeRule.onNode(hasClickAction() and hasText("Require screen lock")).performScrollTo().assertIsDisplayed()
            .fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription),
    )

    /** Where it sits in the page, scrolled or not. */
    private fun top(text: String) = composeRule.onNodeWithText(text).getUnclippedBoundsInRoot().top

    private fun assertLacks(vararg texts: String) = texts.forEach { composeRule.onNodeWithText(it).assertDoesNotExist() }

    private fun inDialog(text: String) = composeRule.onNode(hasText(text) and hasAnyAncestor(isDialog()))

    private fun shownText(): List<String> {
        fun texts(node: SemanticsNode): List<String> =
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + node.children.flatMap(::texts)
        return composeRule.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().flatMap(::texts)
    }

    private val dimitri = TailnetStatus.User(loginName = "dimitri@example.com", displayName = "Dimitri")

    /** With the keyboard up, a screen's last field scrolls into view above it rather than staying under it. */
    @Test
    fun testTheKeyboardDoesNotCoverAScreensField() {
        lateinit var view: View
        composeRule.setContent {
            view = LocalView.current
            Looked(Look.Light) {
                GroupedScreen("Move", onBack = {}, scroll = rememberScrollState()) {
                    Column {
                        Spacer(Modifier.height(600.dp))
                        Text("Their name", Modifier.height(48.dp).testTag("field"))
                    }
                }
            }
        }
        val keyboard = 400
        composeRule.runOnIdle {
            val insets = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, (keyboard * view.resources.displayMetrics.density).toInt())).build()
            ViewCompat.dispatchApplyWindowInsets(view, insets)
        }
        val field = composeRule.onNodeWithTag("field").performScrollTo().getUnclippedBoundsInRoot()
        val root = composeRule.onRoot().getUnclippedBoundsInRoot()
        assertTrue("the field ends at ${field.bottom}, the keyboard starts at ${root.bottom - keyboard.dp}", field.bottom <= root.bottom - keyboard.dp)
    }

    /** A screen's title stays on its bar's one line at the largest font, cut short rather than clipped: TalkBack reads it whole from the pane title. */
    @Test
    fun testALongTitleStaysOnOneLineAtTheLargestFont() {
        val title = "Share Weekly Meal Planner and Shopping List"
        composeRule.setContent {
            Looked(Look.Light) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    GroupedScreen(title, onBack = {}, scroll = rememberScrollState()) { Text("Ann") }
                }
            }
        }
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithText(title, useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        assertEquals(1, layouts.single().lineCount)
    }

    /**
     * Android only: a screen that refreshes with a pull offers Refresh to TalkBack, which can't
     * pull, on its title, which TalkBack lands on: an action shows only on a node it can focus.
     */
    @Test
    fun testAPullToRefreshScreenOffersRefreshToTalkBack() {
        var refreshes = 0
        composeRule.setContent {
            Looked(Look.Light) {
                GroupedScreen("Sharing", onBack = {}, scroll = rememberScrollState(), refresh = { refreshes++ }) { Text("Ann") }
            }
        }
        val refresh = SemanticsMatcher("offers Refresh") { node -> node.config.getOrNull(SemanticsActions.CustomActions)?.any { it.label == "Refresh" } == true }
        val node = composeRule.onNode(hasText("Sharing") and refresh).assertExists().fetchSemanticsNode()
        composeRule.runOnIdle { node.config[SemanticsActions.CustomActions].first { it.label == "Refresh" }.action() }
        composeRule.waitForIdle()
        assertEquals(1, refreshes)
    }

    /**
     * Android only: a grouped page's scroll moves its content and tints its bars as they draw, so
     * the screen around them, its Scaffold, bars and content slot, isn't composed again each frame.
     */
    @OptIn(ExperimentalComposeRuntimeApi::class, InternalComposeApi::class, ComposeToolingApi::class)
    @Test
    fun testAGroupedPagesScrollDoesntRecomposeItsFrame() {
        val entered = mutableListOf<RecomposeScope>()
        val observer = object : CompositionObserver {
            override fun onBeginComposition(composition: ObservableComposition) = Unit
            override fun onScopeEnter(scope: RecomposeScope) { entered += scope }
            override fun onReadInScope(scope: RecomposeScope, value: Any) = Unit
            override fun onScopeExit(scope: RecomposeScope) = Unit
            override fun onEndComposition(composition: ObservableComposition) = Unit
            override fun onScopeInvalidated(scope: RecomposeScope, value: Any?) = Unit
            override fun onScopeDisposed(scope: RecomposeScope) = Unit
        }
        lateinit var slots: CompositionData
        lateinit var scroll: ScrollState
        var shown by mutableStateOf(false)
        composeRule.setContent {
            // Watching from before the page composes, so its first composition is seen too, and
            // keeping the compiler's source information, as Layout Inspector does, to name what composed.
            val composer = currentComposer
            remember { composer.collectParameterInformation(); slots = composer.compositionData; composer.composition.setObserver(observer) }
            scroll = rememberScrollState()
            if (shown) Looked(Look.Light) { GroupedScreen("Long", onBack = {}, scroll = scroll) { Spacer(Modifier.height(3000.dp)) } }
        }
        composeRule.runOnIdle { shown = true }
        // Named by the compiler's source information, so a build without it fails here rather than counting nothing.
        fun groupedScreens() = composeRule.runOnIdle {
            entered.count { (it as IdentifiableRecomposeScope).identity?.let(slots::find)?.sourceInfo?.contains("C(GroupedScreen)") == true }.also { entered.clear() }
        }
        assertEquals("GroupedScreen's first composition, found by its source information", 1, groupedScreens())
        composeRule.onRoot().performTouchInput { swipeUp(durationMillis = 800) }
        assertTrue("the page scrolled", composeRule.runOnIdle { scroll.value } > 0)
        val recomposed = groupedScreens()
        assertTrue("GroupedScreen composed $recomposed times during the swipe", recomposed <= 2)
    }

    @Test
    fun testAFreshInstallOffersTheLockAndYourOwnComputers() {
        var used = false
        var rated = false
        show { SettingsState(version = "1.0.0", build = 12, useMyOwnComputers = { used = true }, rate = { rated = true }) }
        inEveryLook {
            assertShows(
                "Require screen lock", "How long Ovenlight can stay in the background before it locks, if at all.",
                "Use my own computers", "Open apps that run on your own computers. You’ll sign in once to connect them.",
                "Support", "Contact us", "Rate Ovenlight", "Privacy policy", "Acknowledgements", "Version", "1.0.0",
            )
            assertLacks("1.0.0 (12)", "Shared with you", "Your computers", "Sign in to your computers", "Advanced", "Set screen lock")
            assertLockChoice("After 1 minute")
            shownText().forEach(CopyRules::assertNeutral)
        }
        row("Use my own computers").performClick()
        assertTrue(used)
        row("Rate Ovenlight").performClick()
        assertTrue(rated)
    }

    @Test
    fun testVersionRowLeavesOutTheBuildUntilAsked() {
        assertEquals("1.1.0", versionRowText("1.1.0", 35, taps = 0))
        assertEquals("1.1.0", versionRowText("1.1.0", 35, taps = 4))
        assertEquals("1.1.0 (35)", versionRowText("1.1.0", 35, taps = 5))
        assertEquals("1.1.0 (35)", versionRowText("1.1.0", 35, taps = 9))
    }

    @Test
    fun testSharedSummaryNamesOneOrTwoPeopleThenCounts() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("Riley", ConnectionCopy.sharedSummary(context, listOf("Riley")))
        assertEquals("Riley and Sam", ConnectionCopy.sharedSummary(context, listOf("Riley", "Sam")))
        assertEquals("3 people", ConnectionCopy.sharedSummary(context, listOf("Riley", "Sam", "Kim")))
        assertEquals("5 people", ConnectionCopy.sharedSummary(context, listOf("Riley", "Sam", "Kim", "Lee", "Ann")))
    }

    @Test
    @Config(qualifiers = "fr-w411dp-h891dp")
    fun testSharedNamesJoinInEnglishOnAPhoneInAnotherLanguage() {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.FRANCE)
        try {
            var shared by mutableStateOf(listOf(sharedOwner("riley", "Riley", "Recipe Box"), sharedOwner("sam", "Sam", "Notes")))
            show { SettingsState(shared = shared) }
            row("Riley and Sam").assertIsDisplayed()
            shared = shared + sharedOwner("kim", "Kim", "Pantry")
            row("3 people").assertIsDisplayed()
        } finally {
            Locale.setDefault(before)
        }
    }

    /** Settings has one row for everyone who shared, saying who, and it opens Shared with you. */
    @Test
    fun testAGuestSeesEachOwnersApps() {
        show {
            SettingsState(
                shared = listOf(
                    sharedOwner("riley", "Riley", "Recipe Box", "Garden Log"),
                    sharedOwner("sam", "Sam"),
                    // Android only: an invite still joining, or failed, as the launcher's banner says it.
                    sharedOwner("kim", "Kim", joining = listOf("Notes" to JoinError.Network.title("Kim", "Notes"), "Pantry" to null)),
                ),
            )
        }
        inEveryLook {
            composeRule.onNode(hasClickAction() and hasText("Shared with you")).performScrollTo().assertIsDisplayed()
            assertShows("3 people")
            // Nobody's apps or Leave in Settings itself.
            assertLacks("Riley", "Recipe Box", ConnectionCopy.leaveApps("Riley"), "Leaving removes their apps and everything they stored on this phone.")
            // Still not set up for their own computers, so nothing names the network.
            assertShows("Use my own computers")
            assertLacks("Advanced")
            shownText().forEach(CopyRules::assertNeutral)

            row("Shared with you").performClick()
            assertShows("Riley", "Recipe Box", "Garden Log", "Sam", "Kim", "Notes", JoinError.Network.title("Kim", "Notes"), "Pantry")
            // Sam's invite landed but no app is here yet; Pantry is still joining.
            assertEquals(2, composeRule.onAllNodesWithText("Joining…").fetchSemanticsNodes().size)
            assertLacks("Require screen lock")
            shownText().forEach(CopyRules::assertNeutral)
            composeRule.checkAccessibility()
            composeRule.onNodeWithContentDescription("Back").performClick()
            assertShows("Require screen lock", "3 people")
        }
    }

    @Test
    fun testSharedWithYouListsEachPersonsAppsAndTheirLeave() {
        show { SettingsState(shared = listOf(sharedOwner("riley", "Riley", "Recipe Box", "Garden Log"), sharedOwner("kim", "Kim", joining = listOf("Pantry" to null)))) }
        row("Shared with you").performClick()
        inEveryLook {
            // Each person's group in order: their name, their apps, then their Leave.
            val order = listOf("Riley", "Recipe Box", "Garden Log", ConnectionCopy.leaveApps("Riley"), "Kim", "Pantry", ConnectionCopy.leaveApps("Kim"))
            assertShows(*order.toTypedArray())
            val tops = order.map(::top)
            assertEquals(order.toString(), tops.sorted(), tops)
            // An app is one element, its name alone, with nothing to tap.
            for (app in listOf("Recipe Box", "Garden Log")) {
                val node = composeRule.onNode(hasText(app)).fetchSemanticsNode()
                assertEquals(listOf(app), node.config.getOrNull(SemanticsProperties.Text)?.map { it.text })
                assertFalse(node.config.contains(SemanticsActions.OnClick))
            }
            // The invite still joining says so under its app's name.
            assertEquals(listOf("Pantry", "Joining…"), composeRule.onNode(hasText("Pantry")).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.map { it.text })
            for (owner in listOf("Riley", "Kim")) composeRule.onNode(hasClickAction() and hasText(ConnectionCopy.leaveApps(owner))).assertExists()
            assertShows("Leaving removes their apps and everything they stored on this phone.")
        }
    }

    /** Leave asks first, takes that person's group away, and the last one goes back to Settings, whose row goes too. */
    @Test
    fun testLeavingAsksFirst() {
        val left = mutableListOf<String>()
        var shared by mutableStateOf(listOf(sharedOwner("riley", "Riley", "Recipe Box"), sharedOwner("sam", "Sam", "Notes")))
        show {
            SettingsState(shared = shared, leave = { id ->
                left += id
                shared = shared.filter { it.membershipID != id }
            })
        }
        row("Shared with you").performClick()
        inEveryLook {
            row(ConnectionCopy.leaveApps("Riley")).performClick()
            inDialog(ConnectionCopy.leaveTitle("Riley")).assertIsDisplayed()
            inDialog(ConnectionCopy.leaveDetail("Riley")).assertIsDisplayed()
            composeRule.checkAccessibility()
            inDialog("Cancel").performClick()
            assertTrue(left.isEmpty())
            composeRule.onNode(isDialog()).assertDoesNotExist()
        }
        row(ConnectionCopy.leaveApps("Sam")).performClick()
        inDialog(ConnectionCopy.leaveTitle("Sam")).assertIsDisplayed()
        inDialog("Leave").performClick()
        assertEquals(listOf("sam"), left)
        composeRule.onNode(isDialog()).assertDoesNotExist()
        // Sam's group goes, and the page stays for Riley.
        assertLacks("Sam", "Notes", ConnectionCopy.leaveApps("Sam"))
        assertShows("Riley", "Recipe Box")

        row(ConnectionCopy.leaveApps("Riley")).performClick()
        inDialog("Leave").performClick()
        assertEquals(listOf("sam", "riley"), left)
        assertShows("Require screen lock")
        assertLacks("Shared with you", "Riley")
    }

    /** Settings' one row for a signed-in owner's computers, which opens their page. */
    private fun openComputers() = composeRule.onNode(hasClickAction() and hasText("Your computers")).performScrollTo().performClick()

    /** Stuck, the row's message is the instruction: Reconnect would only queue up behind what's stuck. */
    @Test
    fun testAStuckOwnerIsToldToReopenAndOfferedNoReconnect() {
        show { SettingsState(owner = OwnerSettings(NodeState.Failed(ConnectionCopy.stuck), deviceName = "pixel-9"), reconnect = {}, stopUsingMyOwnComputers = {}) }
        assertShows(ConnectionCopy.stuck)
        openComputers()
        assertShows("Status", ConnectionCopy.stuck, "Sign out")
        assertLacks("Reconnect")
    }

    /** With the node off and no status to read, a signed-in owner can still sign out or reconnect. */
    @Test
    fun testAnOwnerWhoseNodeIsOffCanSignOutOrReconnect() {
        var reconnects = 0
        var signedOut = 0
        show { SettingsState(owner = OwnerSettings(NodeState.Idle, deviceName = "pixel-9"), reconnect = { reconnects++ }, stopUsingMyOwnComputers = { signedOut++ }) }
        openComputers()
        inEveryLook {
            assertShows("Status", NodeState.Idle.summary(lockedOut = false), "Reconnect", "Sign out")
            assertLacks("Stop using my own computers")
        }
        row("Reconnect").performClick()
        assertEquals(1, reconnects)
        row("Sign out").performClick()
        inDialog("Sign out").performClick()
        assertEquals(1, signedOut)
    }

    /**
     * A signed-in owner's node can look ready and carry nothing, so Reconnect shows once it's up as
     * well as at Off: on Your computers once signed in, on Settings before.
     */
    @Test
    fun testReconnectShowsOffOrSignedInAndNeverOnTheWayIn() {
        var owner by mutableStateOf<OwnerSettings?>(null)
        show { SettingsState(owner = owner) }
        fun reconnects(state: NodeState, hasNoAccount: Boolean = false): Boolean {
            owner = OwnerSettings(state, hasNoAccount = hasNoAccount, deviceName = "pixel-9")
            composeRule.waitForIdle()
            val page = owner!!.hasPage
            if (page) openComputers()
            val shows = composeRule.onAllNodesWithText("Reconnect").fetchSemanticsNodes().isNotEmpty()
            if (page) composeRule.onNodeWithContentDescription("Back").performClick()
            return shows
        }
        for (state in listOf(NodeState.Idle, NodeState.Failed("No network"), NodeState.Connecting, NodeState.Ready, NodeState.Retrying(1))) {
            assertTrue("$state", reconnects(state))
        }
        for (state in listOf(NodeState.Starting, NodeState.NeedsLogin(URI("https://login.example")), NodeState.AwaitingApproval, NodeState.Failed(ConnectionCopy.stuck))) {
            assertFalse("$state", reconnects(state))
        }
        for (state in listOf(NodeState.Connecting, NodeState.Ready, NodeState.Retrying(1))) {
            assertFalse("$state with no account", reconnects(state, hasNoAccount = true))
        }
        for (state in listOf(NodeState.Idle, NodeState.Failed("No network"))) {
            assertTrue("$state with no account", reconnects(state, hasNoAccount = true))
        }
        owner = null
        composeRule.waitForIdle()
        assertLacks("Reconnect")
    }

    @Test
    fun testBeforeTheSignInPageTheStateShows() {
        var stopped = false
        show { SettingsState(owner = OwnerSettings(NodeState.Starting, hasNoAccount = true, deviceName = "pixel-9"), stopUsingMyOwnComputers = { stopped = true }) }
        inEveryLook {
            assertShows("Your computers", NodeState.Connecting.summary(lockedOut = false), "Stop using my own computers")
            assertLacks("Use my own computers", "Sign in to your computers", "Sign out", "Approve this phone")
        }
        row("Stop using my own computers").performClick()
        assertTrue(stopped)
    }

    @Test
    fun testTheOwnerSigningIn() {
        val login = URI("https://login.example.com/a/1234")
        var signedIn: URI? = null
        show { SettingsState(owner = OwnerSettings(NodeState.NeedsLogin(login), hasNoAccount = true, deviceName = "pixel-9"), signIn = { signedIn = it }) }
        inEveryLook {
            assertShows("Sign in to your computers", "Stop using my own computers")
            assertLacks("Your computers", "Use my own computers", "Sign out", "Approve this phone")
        }
        row("Sign in to your computers").performClick()
        assertEquals(login, signedIn)
    }

    /**
     * With no account signed in, or at a sign-in, the computers stay on Settings as they were,
     * and no row opens their page. An account going to a sign-in takes the page back to Settings.
     */
    @Test
    fun testBeforeAnAccountTheComputersStayOnSettings() {
        val login = URI("https://login.example.com/a/1234")
        var owner by mutableStateOf(OwnerSettings(NodeState.Ready, account = dimitri, deviceName = "pixel-9"))
        show { SettingsState(owner = owner) }
        openComputers()
        assertShows("Status")
        val states = listOf(
            OwnerSettings(NodeState.NeedsLogin(login), hasNoAccount = true, deviceName = "pixel-9") to listOf("Sign in to your computers", "Stop using my own computers"),
            OwnerSettings(NodeState.Starting, hasNoAccount = true, deviceName = "pixel-9") to listOf("Your computers", "Connecting", "Stop using my own computers"),
            OwnerSettings(NodeState.Idle, hasNoAccount = true, deviceName = "pixel-9") to listOf("Your computers", "Off", "Reconnect", "Stop using my own computers"),
            OwnerSettings(NodeState.NeedsLogin(null), hasNoAccount = true, deviceName = "pixel-9") to listOf("Your computers", ConnectionCopy.couldNotConnect, "Reconnect", "Stop using my own computers"),
            // An account at a sign-in again: still its way in, not the page.
            OwnerSettings(NodeState.NeedsLogin(login), account = dimitri, deviceName = "pixel-9") to listOf("Sign in to your computers"),
        )
        for ((state, shows) in states) {
            owner = state
            composeRule.waitForIdle()
            inEveryLook {
                assertShows(*shows.toTypedArray())
                assertLacks("Status", "Tailscale account", "Tailnet", "This phone", "pixel-9", "Advanced")
                // The state's row reads as one element, with nothing to tap.
                for (node in composeRule.onAllNodes(hasText("Your computers")).fetchSemanticsNodes()) assertFalse("$state", node.config.contains(SemanticsActions.OnClick))
            }
        }
    }

    /** Signed in, Settings has one row for the computers, saying who's connected, and the rest is on its page. */
    @Test
    fun testASignedInOwnersComputersAreOneRow() {
        show { SettingsState(owner = OwnerSettings(NodeState.Ready, account = dimitri, tailnet = "example.com", deviceName = "pixel-9"), version = "1.0.0") }
        inEveryLook {
            val node = composeRule.onNode(hasClickAction() and hasText("Your computers")).performScrollTo().assertIsDisplayed().fetchSemanticsNode()
            assertEquals(listOf("Your computers", "Connected as Dimitri"), node.config.getOrNull(SemanticsProperties.Text)?.map { it.text })
            assertLacks(
                "Reconnect", "Sign out", "Advanced", "Status", "Tailnet", "Tailscale account", "This phone", "pixel-9", "dimitri@example.com",
                "Approve this phone", "Stop using my own computers", "Sign in to your computers", "Use my own computers",
            )
            assertShows("Pilot Light", "Version")
        }
        openComputers()
        assertLacks("Require screen lock")
        assertShows("Status")
    }

    /** Your computers, top to bottom: the connection's details, Reconnect with what it's for, and Sign out last. Back goes to Settings. */
    @Test
    fun testTheComputersPageHoldsItsDetailsReconnectAndSignOut() {
        var reconnects = 0
        var closed = false
        show(onClose = { closed = true }) {
            SettingsState(owner = OwnerSettings(NodeState.Ready, account = dimitri, tailnet = "example.com", deviceName = "pixel-9"), reconnect = { reconnects++ })
        }
        val footer = "Restarts this phone’s connection to your computers. Try it if an app won’t open and its computer is awake and online."
        inEveryLook {
            openComputers()
            val order = listOf(
                "Status", NodeState.Ready.summary(lockedOut = false), "Tailscale account", "dimitri@example.com", "Tailnet", "example.com",
                "This phone", "pixel-9", "Reconnect", footer, "Sign out",
            )
            assertShows(*order.toTypedArray())
            val tops = order.map(::top)
            assertEquals(order.toString(), tops.sorted(), tops)
            // Each detail is one element, its name and value, with nothing to tap.
            for (detail in listOf("Status", "Tailscale account", "Tailnet", "This phone")) {
                assertFalse(detail, composeRule.onNode(hasText(detail)).fetchSemanticsNode().config.contains(SemanticsActions.OnClick))
            }
            assertLacks("Approve this phone", "Require screen lock", "Stop using my own computers")
            // The back arrow and Back both return to Settings, not out of it.
            if (look.value == Look.Dark) {
                composeRule.runOnUiThread { back.onBackPressed() }
            } else {
                composeRule.onNodeWithContentDescription("Back").performClick()
            }
            assertShows("Require screen lock")
            assertFalse(closed)
        }
        openComputers()
        row("Reconnect").performClick()
        assertEquals(1, reconnects)
    }

    @Test
    fun testConnectedWithoutADisplayNameShowsTheLogin() {
        show { SettingsState(owner = OwnerSettings(NodeState.Ready, account = TailnetStatus.User("dimitri@example.com", ""), deviceName = "pixel-9")) }
        inEveryLook { assertShows("Connected as dimitri@example.com") }
    }

    @Test
    fun testAwaitingApproval() {
        var approving = false
        show {
            SettingsState(owner = OwnerSettings(NodeState.AwaitingApproval, account = dimitri, deviceName = "pixel-9"), approve = { approving = true })
        }
        assertShows("Your computers", NodeState.AwaitingApproval.summary(lockedOut = false))
        assertLacks("Approve this phone")
        openComputers()
        inEveryLook {
            assertShows("Status", NodeState.AwaitingApproval.summary(lockedOut = false), "Tailscale account", "dimitri@example.com", "Approve this phone", "Sign out")
            assertTrue(top("Approve this phone") < top("Sign out"))
            assertLacks("Reconnect", "Stop using my own computers", "Sign in to your computers")
        }
        row("Approve this phone").performClick()
        assertTrue(approving)
    }

    /** Sign out asks first, and once it's done the page goes back to Settings by itself. */
    @Test
    fun testSignOutAsksFirst() {
        var signedOut = 0
        var owner by mutableStateOf<OwnerSettings?>(OwnerSettings(NodeState.Ready, account = dimitri, deviceName = "pixel-9"))
        show { SettingsState(owner = owner, stopUsingMyOwnComputers = { signedOut++; owner = null }) }
        openComputers()
        inEveryLook {
            row("Sign out").performClick()
            inDialog("Sign out of your computers?").assertIsDisplayed()
            inDialog("This removes the apps found on your computers and everything they stored on this phone. The apps stay on your computers, and signing in again with this account brings them back, without what they stored here.").assertIsDisplayed()
            composeRule.checkAccessibility()
            inDialog("Cancel").performClick()
            assertEquals(0, signedOut)
        }
        row("Sign out").performClick()
        inDialog("Sign out").performClick()
        assertEquals(1, signedOut)
        composeRule.onNode(isDialog()).assertDoesNotExist()
        assertShows("Require screen lock", "Use my own computers")
        assertLacks("Status")
    }

    @Test
    fun testStopUsingMyOwnComputersAsksFirstWhenItRemovesApps() {
        var stopped = 0
        var owner by mutableStateOf(
            OwnerSettings(NodeState.NeedsLogin(URI("https://login.example.com/a/1234")), hasNoAccount = true, deviceName = "pixel-9", hasFoundApps = true),
        )
        show { SettingsState(owner = owner, stopUsingMyOwnComputers = { stopped++ }) }
        inEveryLook {
            row("Stop using my own computers").performClick()
            inDialog("Stop using your own computers?").assertIsDisplayed()
            inDialog("This removes the apps found on your computers and everything they stored on this phone. The apps stay on your computers, and signing in again with this account brings them back, without what they stored here.").assertIsDisplayed()
            composeRule.checkAccessibility()
            inDialog("Cancel").performClick()
            assertEquals(0, stopped)
        }
        row("Stop using my own computers").performClick()
        inDialog("Stop using my own computers").performClick()
        assertEquals(1, stopped)
        composeRule.onNode(isDialog()).assertDoesNotExist()

        owner = owner.copy(hasFoundApps = false)
        row("Stop using my own computers").performClick()
        assertEquals("with none to remove, one tap", 2, stopped)
        composeRule.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun testWithNoScreenLockSettingsSaysSo() {
        var opened = false
        show { SettingsState(noScreenLock = true, setScreenLock = { opened = true }) }
        inEveryLook {
            assertShows("Require screen lock", "Ovenlight can’t lock until this phone has a screen lock.", "Set screen lock")
            assertLacks("How long Ovenlight can stay in the background before it locks, if at all.")
        }
        row("Set screen lock").performClick()
        assertTrue(opened)
    }

    /**
     * As on the iPhone: the lock row is one control named for the lock, with its choice as the
     * state TalkBack says after the name, so Voice Access takes the name alone.
     */
    @Test
    fun testTheLockRowIsNamedWithItsChoiceAsTheValue() {
        show { SettingsState(lockAfterSeconds = 300) }
        val row = composeRule.onNode(hasClickAction() and hasText("Require screen lock")).performScrollTo().fetchSemanticsNode()
        assertEquals(listOf("Require screen lock"), row.config.getOrNull(SemanticsProperties.Text)?.map { it.text })
        assertLockChoice("After 5 minutes")
    }

    @Test
    fun testTheDelayDialogChoosesEachValue() {
        var state by mutableStateOf(SettingsState())
        state = state.copy(setLockAfter = { state = state.copy(lockAfterSeconds = it) })
        show { state }
        val choices = listOf("Immediately" to 0, "After 5 minutes" to 300, "After 15 minutes" to 900, "Off" to LockManager.OFF, "After 1 minute" to 60)
        inEveryLook {
            for ((label, seconds) in choices) {
                row("Require screen lock").performClick()
                for ((each, _) in choices) inDialog(each).assertIsDisplayed()
                composeRule.checkAccessibility()
                inDialog(label).performClick()
                composeRule.onNode(isDialog()).assertDoesNotExist()
                assertEquals(seconds, state.lockAfterSeconds)
                assertLockChoice(label)
            }
            // Cancel keeps the delay.
            row("Require screen lock").performClick()
            inDialog("Cancel").performClick()
            assertEquals(60, state.lockAfterSeconds)
        }
    }

    @Test
    fun testTurningTheLockOffAsksFirst() {
        val asked = mutableListOf<String>()
        var confirmed = false
        var state by mutableStateOf(SettingsState())
        state = state.copy(setLockAfter = { state = state.copy(lockAfterSeconds = it) }, confirm = { asked += it; confirmed })
        show { state }
        fun choose(label: String) {
            row("Require screen lock").performClick()
            inDialog(label).performClick()
            composeRule.onNode(isDialog()).assertDoesNotExist()
        }

        choose("Off")
        assertEquals(listOf("Turn off Ovenlight’s lock"), asked)
        assertEquals("a canceled prompt keeps the delay", 60, state.lockAfterSeconds)
        assertLockChoice("After 1 minute")

        confirmed = true
        choose("Off")
        assertEquals(LockManager.OFF, state.lockAfterSeconds)
        assertLockChoice("Off")
        choose("Off")
        assertEquals("choosing it again asks nothing", 2, asked.size)

        choose("After 5 minutes")
        assertEquals("back to a delay asks nothing", 2, asked.size)
        assertEquals(300, state.lockAfterSeconds)
    }

    /** The owner's Pilot Light row says On while it covers them, and opens Pilot Light over Settings. */
    @Test
    fun testThePilotLightRowSaysOnAndOpensIt() {
        show {
            SettingsState(
                owner = OwnerSettings(NodeState.Ready, account = dimitri, deviceName = "pixel-9"), pilotLightOn = true,
                pilotLight = { onBack -> TextButton(onClick = onBack) { Text("Pilot Light page") } },
            )
        }
        assertShows("Pilot Light", "On")
        row("Pilot Light").performClick()
        composeRule.onNodeWithText("Pilot Light page").performClick()
        assertShows("Require screen lock")
    }

    /**
     * The row says what's wrong: a subscription Play holds or paused, then Android's
     * notifications off for Ovenlight while Pilot Light is on. Neither is said without Pilot Light.
     */
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun testSettingsPilotLightRowSaysWhatIsWrong() {
        var state by mutableStateOf(SettingsState(owner = OwnerSettings(NodeState.Ready, account = dimitri, deviceName = "pixel-9"), pilotLightOn = true, notificationsOff = true))
        show { state }
        fun assertOneLine(text: String) {
            val layouts = mutableListOf<TextLayoutResult>()
            row(text)
            composeRule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
            assertEquals(text, 1, layouts.single().lineCount)
        }
        inEveryLook { assertShows("Pilot Light", "Notifications off") }
        assertOneLine("Notifications off")
        assertLacks("On")
        // Another purchase covers an owner whose own is on hold, so the row says what the page does.
        state = state.copy(pilotLightOnHold = true)
        assertShows("Notifications off")
        assertLacks("Paused or on hold")
        state = state.copy(notificationsOff = false)
        assertShows("On")
        state = state.copy(pilotLightOn = false)
        assertShows("Paused or on hold")
        assertOneLine("Paused or on hold")
        assertLacks("On")
        state = state.copy(pilotLightOnHold = false)
        assertLacks("Paused or on hold", "Notifications off", "On")
        state = state.copy(pilotLightOn = true)
        assertShows("On")
    }

    /**
     * As the page's title does, the row says Subscribed while this phone's purchase covers and no
     * computer has taken it, and On once one has. What's wrong comes first: paused or on hold, then
     * notifications off.
     */
    @Test
    fun testTheSettingsRowSaysSubscribedUntilAComputerHasThePurchase() {
        val on = PilotLightComputer.Status(PilotLightStatus(active = true))
        val off = PilotLightComputer.Status(PilotLightStatus())
        assertTrue("bought here, no computer read yet", PilotLightStore.onlySubscribed(Coverage.Own, emptyMap()))
        assertTrue("bought here, none on", PilotLightStore.onlySubscribed(Coverage.Own, mapOf("a" to off, "b" to PilotLightComputer.TooOld(updatesItself = true))))
        assertFalse("one on", PilotLightStore.onlySubscribed(Coverage.Own, mapOf("a" to off, "b" to on)))
        assertFalse("covered by another store", PilotLightStore.onlySubscribed(Coverage.Elsewhere, mapOf("b" to on)))
        assertFalse("not covered", PilotLightStore.onlySubscribed(Coverage.None, emptyMap()))
        var state by mutableStateOf(SettingsState(owner = OwnerSettings(NodeState.Ready, account = dimitri, deviceName = "pixel-9"), pilotLightOn = true, pilotLightSubscribed = PilotLightStore.onlySubscribed(Coverage.Own, emptyMap())))
        show { state }
        inEveryLook { assertShows("Pilot Light", "Subscribed") }
        assertLacks("On")
        state = state.copy(notificationsOff = true)
        assertShows("Notifications off")
        assertLacks("Subscribed")
        state = state.copy(pilotLightOn = false, pilotLightOnHold = true, notificationsOff = false)
        assertShows("Paused or on hold")
        assertLacks("Subscribed")
        state = state.copy(pilotLightOn = true, pilotLightOnHold = false, pilotLightSubscribed = false)
        assertShows("On")
        assertLacks("Subscribed")
    }

    /** Signed out, a phone that holds a purchase keeps its Pilot Light row, which opens the page, and one that doesn't has none. */
    @Test
    fun testSettingsKeepsPilotLightForASignedOutSubscriber() {
        var state by mutableStateOf(
            SettingsState(
                pilotLightOn = true, pilotLightSubscribed = true, pilotLightHeldHere = true,
                pilotLight = { onBack -> TextButton(onClick = onBack) { Text("Pilot Light page") } },
            ),
        )
        show { state }
        inEveryLook { assertShows("Use my own computers", "Pilot Light", "Subscribed") }
        row("Pilot Light").performClick()
        composeRule.onNodeWithText("Pilot Light page").performClick()
        assertShows("Require screen lock")
        state = state.copy(pilotLightOn = false, pilotLightSubscribed = false, pilotLightHeldHere = false)
        assertLacks("Pilot Light")
    }

    /** Signed out, a subscription Play holds for a payment it couldn't take keeps its row, which says so and opens the page. */
    @Test
    fun testASignedOutOwnerKeepsPilotLightWhileItsPaymentFails() {
        var state by mutableStateOf(SettingsState(pilotLightOnHold = true, pilotLight = { onBack -> TextButton(onClick = onBack) { Text("Pilot Light page") } }))
        show { state }
        inEveryLook { assertShows("Use my own computers", "Pilot Light", "Paused or on hold") }
        row("Pilot Light").performClick()
        composeRule.onNodeWithText("Pilot Light page").performClick()
        assertShows("Require screen lock")
        state = state.copy(pilotLightOnHold = false)
        assertLacks("Pilot Light", "Paused or on hold")
    }

    /**
     * Every sign-out question says, after what goes, that a renewing subscription goes on, one in
     * Play's grace period included, and that one paused or on hold may renew later. It says
     * nothing of one that does neither.
     */
    @Test
    fun testSigningOutNamesARenewingSubscription() {
        val detail = "This removes the apps found on your computers and everything they stored on this phone. The apps stay on your computers, and signing in again with this account brings them back, without what they stored here."
        val renewing = "Your Pilot Light subscription keeps renewing until you cancel it. Pilot Light stays in Settings, so you can manage it there."
        val onHold = "Your Pilot Light subscription is paused, or a payment didn’t go through. Either way, Google Play can renew it on its own later. Pilot Light stays in Settings, so you can manage or cancel it there."
        var renews by mutableStateOf(true)
        var held by mutableStateOf(false)
        var owner by mutableStateOf(OwnerSettings(NodeState.Ready, account = dimitri, deviceName = "pixel-9"))
        show { SettingsState(owner = owner, pilotLightOn = !held, pilotLightHeldHere = !held, pilotLightRenews = renews, pilotLightOnHold = held) }
        fun ask(open: () -> Unit, row: String, title: String) {
            open()
            // Renewing (a grace period is too, as Play says it), paused or on hold, then neither.
            for ((on, hold, said) in listOf(Triple(true, false, "$detail $renewing"), Triple(false, true, "$detail $onHold"), Triple(false, false, detail))) {
                renews = on
                held = hold
                row(row).performClick()
                inDialog(title).assertIsDisplayed()
                inDialog(said).assertIsDisplayed()
                inDialog("Cancel").performClick()
            }
        }
        ask({ openComputers() }, "Sign out", "Sign out of your computers?")
        composeRule.onNodeWithContentDescription("Back").performClick()
        owner = OwnerSettings(NodeState.NeedsLogin(URI("https://login.example.com/a/1234")), hasNoAccount = true, deviceName = "pixel-9", hasFoundApps = true)
        ask({}, "Stop using my own computers", "Stop using your own computers?")
    }

    /** Opened alone, from the launcher's card, Pilot Light's back goes to the launcher. */
    @Test
    fun testPilotLightFromTheCardClosesOnBack() {
        var closed = false
        composeRule.setContent {
            Looked(look.value) {
                SettingsScreen(
                    SettingsState(pilotLight = { onBack -> TextButton(onClick = onBack) { Text("Pilot Light page") } }),
                    onClose = { closed = true }, pages = remember { RootSheet.Settings(SettingsPage.PilotLight).pages },
                )
            }
        }
        composeRule.onNodeWithText("Pilot Light page").performClick()
        assertTrue(closed)
    }

    @Test
    fun testAcknowledgementsShowsTheNotices() {
        var closed = false
        show(onClose = { closed = true }) { SettingsState(notices = { "Go standard library\nBSD-3-Clause\n\n\nSource Serif 4\nSIL OFL 1.1" }) }
        inEveryLook {
            row("Acknowledgements").performClick()
            composeRule.onNodeWithText("Go standard library", substring = true).assertIsDisplayed()
            composeRule.onNodeWithText("Source Serif 4", substring = true).assertIsDisplayed()
            assertLacks("Require screen lock")
            composeRule.checkAccessibility()
            // The back arrow and Back both return to Settings, not out of it.
            if (look.value == Look.Dark) {
                composeRule.runOnUiThread { back.onBackPressed() }
            } else {
                composeRule.onNodeWithContentDescription("Back").performClick()
            }
            assertShows("Require screen lock")
            assertFalse(closed)
        }
        composeRule.onNodeWithContentDescription("Back").performClick()
        assertTrue(closed)
    }

    @Test
    fun testComingBackFromAcknowledgementsKeepsThePlace() {
        show { SettingsState(owner = OwnerSettings(NodeState.Ready, account = dimitri, tailnet = "dimitri@example.com", deviceName = "pixel-9")) }
        inEveryLook {
            row("Acknowledgements").performClick()
            composeRule.onNodeWithContentDescription("Back").performClick()
            // Not scrolled to again: still where it was.
            composeRule.onNodeWithText("Acknowledgements").assertIsDisplayed()
        }
    }

    @Test
    fun testAcknowledgementsSaysWhenTheLicensesAreMissing() {
        show { SettingsState(notices = { null }) }
        inEveryLook {
            row("Acknowledgements").performClick()
            composeRule.onNodeWithText("The licenses are missing from this build.").assertIsDisplayed()
            composeRule.checkAccessibility()
            composeRule.onNodeWithContentDescription("Back").performClick()
        }
    }

    @Test
    fun testContactUsWithNoEmailAppSaysWhereToWrite() {
        var privacy = false
        show { SettingsState(contactUs = { MailDraft(subject = "Ovenlight", body = "Ovenlight: 1.0 (1)") }, privacyPolicy = { privacy = true }) }
        inEveryLook {
            row("Contact us").performClick()
            inDialog("No email app").assertIsDisplayed()
            inDialog("Write to team@snowyghost.com.").assertIsDisplayed()
            inDialog("Copy address").assertIsDisplayed()
            inDialog("Copy message").assertIsDisplayed()
            composeRule.checkAccessibility()
            inDialog("OK").performClick()
            composeRule.onNode(isDialog()).assertDoesNotExist()
        }
        row("Privacy policy").performClick()
        assertTrue(privacy)
    }
}
