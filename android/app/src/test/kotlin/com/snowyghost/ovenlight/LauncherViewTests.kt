package com.snowyghost.ovenlight

import android.app.Application
import android.app.UiModeManager
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.URI
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The launcher from hand-made states: every card, banner, grid size and menu. Labels are checked
 * here (see checkAccessibility); contrast and touch targets on a device, in ScreenAccessibilityTests.
 */
// Native graphics, which vector icons need to draw.
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w412dp-h915dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LauncherViewTests {
    @get:Rule
    val composeRule = createComposeRule()

    private val recipes = WebApp(name = "Recipe Box", startURL = URI("https://recipe-box.tail1.ts.net/"), discovered = true)
    private val guide = WebApp(
        name = "House Guide", startURL = URI("https://house-guide.tail2.ts.net/"), membershipID = "m1", sharedBy = "Riley", isNew = true,
    )
    private val garden = WebApp(name = "Garden Log", startURL = URI("https://garden-log.tail1.ts.net/"), discovered = true)
    private val apps = listOf(recipes, guide, garden)
    private val sharedTile = "House Guide, ${ConnectionCopy.sharedBy("Riley")}"

    private fun invite(id: String, name: String) = InviteLink(
        control = URI("https://controlplane.tailscale.com"), key = "tskey-$id", owner = "Riley", app = name.lowercase().replace(' ', '-'),
        invite = id, host = "${name.lowercase().replace(' ', '-')}.tail2.ts.net", name = name, to = "Sam",
    )

    private fun membership(vararg invites: InviteLink) = Membership(invites.firstOrNull() ?: invite("i0", "House Guide"), id = "m1")
        .copy(pendingClaims = invites.map { PendingClaim(it, Instant.ofEpochSecond(1_000)) })

    private fun show(state: LauncherState, fontScale: Float = 1f) {
        composeRule.setContent {
            OvenlightTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) { LauncherView(state) }
            }
        }
        composeRule.checkAccessibility()
    }

    private fun columns(): Int? = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.CollectionInfo))
        .fetchSemanticsNode().config.getOrNull(SemanticsProperties.CollectionInfo)?.columnCount

    private fun tile(description: String) = composeRule.onNodeWithContentDescription(description)

    private fun stateOf(description: String) = tile(description).fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)

    /** Only the owner's cards name the network, shown only while this phone uses its own computers; a guest can see every other launcher label. */
    @Test
    fun testGuestsSeeNoNetworkName() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val ownerOnly = setOf("launcher_connect_body", "launcher_approve_body", "launcher_approve_body_spoken", "launcher_sign_in_again_body", "launcher_failed_body", "launcher_signed_in_body")
        val labels = R.string::class.java.fields.filter { it.name.startsWith("launcher_") && it.name !in ownerOnly }
        assertTrue(labels.size > 20)
        for (field in labels) CopyRules.assertNeutral(context.getString(field.getInt(null), "Riley"))
    }

    /** TalkBack reads the approval card in the same words, with the three dots said instead of their glyph. */
    @Test
    fun testTheApprovalCardIsReadInTheSameWords() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val shown = context.getString(R.string.launcher_approve_body, "Pixel")
        val spoken = context.getString(R.string.launcher_approve_body_spoken, "Pixel")
        assertEquals(shown.replace("open its \u2022\u2022\u2022 menu", "open its three-dot menu"), spoken)
    }

    @Test
    fun testWelcome() {
        val presented = mutableListOf<RootSheet>()
        var signIns = 0
        var cancels = 0
        show(LauncherState(present = { presented += it }, signIn = { signIns++ }, cancelSignIn = { cancels++ }))
        composeRule.onNodeWithText(LauncherWelcome.title).assertIsDisplayed()
        // Two groups, each a lead-in over its button, and the way to set up under the owner's.
        val title = composeRule.onNodeWithText(LauncherWelcome.title).getUnclippedBoundsInRoot()
        val invite = composeRule.onNodeWithText("Got an invite?").assertIsDisplayed().getUnclippedBoundsInRoot()
        val join = composeRule.onNodeWithText("Join with invite").getUnclippedBoundsInRoot()
        val owner = composeRule.onNodeWithText("Make your own apps?").assertIsDisplayed().getUnclippedBoundsInRoot()
        val connect = composeRule.onNodeWithText("Connect my computer").getUnclippedBoundsInRoot()
        val setUp = composeRule.onNodeWithContentDescription("Here’s how to set up your computer").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(title.bottom <= invite.top && invite.bottom <= join.top && join.bottom <= owner.top && owner.bottom <= connect.top && connect.bottom <= setUp.top)
        assertTrue("the groups sit further apart than a lead-in from its button", owner.top - join.bottom > connect.top - owner.bottom + 20.dp)
        assertTrue("both buttons are 56 high", join.bottom - join.top >= 56.dp && connect.bottom - connect.top >= 56.dp)
        assertTrue("the link line is a 48 dp target", setUp.bottom - setUp.top >= 48.dp)
        composeRule.onNodeWithText("Use my own computers").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Lock Ovenlight").assertDoesNotExist()
        composeRule.onNodeWithText("Join with invite").performClick()
        assertTrue(presented.single() is RootSheet.Join)
        assertEquals("Join ends a sign-in under way first", 1, cancels)
        composeRule.onNodeWithText("Connect my computer").performClick()
        assertEquals(1, signIns)
        composeRule.onNodeWithContentDescription("More").performClick()
        composeRule.onNodeWithText("Add app").assertDoesNotExist()
    }

    /** The link line under Connect my computer opens Set up my computer and turns nothing on. */
    @Test
    fun testTheWelcomeScreenPointsToTheSetup() {
        assertEquals("Not set up yet? Here’s how", LauncherWelcome.setUpLeadIn + LauncherWelcome.setUpLink)
        val presented = mutableListOf<RootSheet>()
        var signIns = 0
        show(LauncherState(present = { presented += it }, signIn = { signIns++ }))
        composeRule.onNodeWithContentDescription("Here’s how to set up your computer").performClick()
        assertEquals(listOf<RootSheet>(RootSheet.SetUpComputer), presented)
        assertEquals(0, signIns)
    }

    /**
     * While Connect my computer's sign-in waits the welcome stays, without the pill: the button
     * shows it's opening and can't be tapped again, Cancel takes the link line's place, the slow
     * line comes at 8 seconds, and Try again once it fails or the phone is offline.
     */
    @Test
    fun testConnectMyComputerWorksInPlaceAndCancelGoesBack() {
        var signIns = 0
        var cancels = 0
        var state by mutableStateOf(
            LauncherState(
                ownerEnabled = true, ownerState = NodeState.Failed("Couldn’t connect."), signInStage = NodeManager.SignInStage.Starting,
                signIn = { signIns++ }, cancelSignIn = { cancels++ },
            ),
        )
        composeRule.setContent { OvenlightTheme { LauncherView(state) } }
        composeRule.checkAccessibility()
        composeRule.onNodeWithText(LauncherWelcome.title).assertIsDisplayed()
        composeRule.onNodeWithText("Couldn’t connect.", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Opening Tailscale…").assertIsDisplayed()
        val busy = composeRule.onNode(hasText("Opening Tailscale…") and hasClickAction())
        busy.assertIsNotEnabled()
        busy.performClick()
        composeRule.runOnIdle { busy.fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() }
        assertEquals("a busy button takes no second activation, TalkBack's included", 0, signIns)
        composeRule.onNodeWithContentDescription("Here’s how to set up your computer").assertDoesNotExist()
        composeRule.onNodeWithText(LauncherWelcome.slow).assertDoesNotExist()
        // The line under the button has its slot while empty, so nothing moves when it shows.
        fun cancelTop() = composeRule.onNodeWithText("Cancel").getUnclippedBoundsInRoot().top
        val cancelAt = cancelTop()
        composeRule.onNodeWithText("Cancel").performClick()
        assertEquals(1, cancels)

        state = state.copy(signInStage = NodeManager.SignInStage.Slow)
        composeRule.onNodeWithText("This can take a moment on a slow connection.").assertIsDisplayed()
        composeRule.onNodeWithText("Opening Tailscale…").assertIsDisplayed()
        assertEquals(cancelAt, cancelTop())

        // Offline while it starts, the button keeps working with the failure's line under it.
        state = state.copy(signInStage = NodeManager.SignInStage.Starting, phoneOffline = true)
        composeRule.onNodeWithText("Couldn’t reach Tailscale. Check your connection.").assertIsDisplayed()
        composeRule.onNode(hasText("Opening Tailscale…") and hasClickAction()).assertIsNotEnabled()
        composeRule.onNodeWithText("Try again").assertDoesNotExist()
        assertEquals(cancelAt, cancelTop())

        for (offline in listOf(false, true)) {
            state = state.copy(signInStage = NodeManager.SignInStage.Failed, phoneOffline = offline)
            composeRule.onNodeWithText("Couldn’t reach Tailscale. Check your connection.").assertIsDisplayed()
            composeRule.onNodeWithText("Cancel").assertIsDisplayed()
            assertEquals(cancelAt, cancelTop())
            signIns = 0
            composeRule.onNodeWithText("Try again").assertIsEnabled().performClick()
            assertEquals(1, signIns)
        }

        // Begun with owner mode on already, from Set up my computer, it leaves the launcher as it is.
        state = state.copy(ownerWasEnabled = true, phoneOffline = false)
        composeRule.onNodeWithText(LauncherWelcome.title).assertDoesNotExist()
        state = state.copy(signInStage = NodeManager.SignInStage.None, ownerEnabled = false)
        composeRule.onNodeWithText("Connect my computer").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Here’s how to set up your computer").assertIsDisplayed()
    }

    /** At the largest font size the welcome scrolls, and every label wraps rather than being cut. */
    @Test
    @Config(qualifiers = "w320dp-h568dp")
    fun testTheWelcomeAtTheLargestFontScrolls() {
        show(LauncherState(), fontScale = 2f)
        composeRule.onNode(hasScrollAction()).assertExists()
        composeRule.onNodeWithText("Connect my computer").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Here’s how to set up your computer").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun testTopRow() {
        val presented = mutableListOf<RootSheet>()
        var locked = false
        show(LauncherState(apps = listOf(recipes), ownerEnabled = true, lock = { locked = true }, present = { presented += it }))
        composeRule.onNodeWithContentDescription("Lock Ovenlight").performClick()
        assertTrue(locked)
        composeRule.onNodeWithContentDescription("More").performClick()
        composeRule.onNodeWithText("People & sharing").assertDoesNotExist()
        composeRule.onNodeWithText("Add app").performClick()
        composeRule.onNodeWithContentDescription("More").performClick()
        composeRule.onNodeWithText(ConnectionCopy.joinWithInvite).performClick()
        composeRule.onNodeWithContentDescription("More").performClick()
        composeRule.onNodeWithText("Settings").performClick()
        assertEquals(RootSheet.AddApp, presented[0])
        assertNull("Join with invite opens the join sheet without an invite", (presented[1] as RootSheet.Join).request.invite)
        assertTrue(presented[2] is RootSheet.Settings)
    }

    @Test
    fun testACoveredLauncherTakesNoKeyboardFocus() {
        var covered by mutableStateOf(false)
        lateinit var focus: FocusManager
        // Read from focus itself: covered, the launcher has no semantics for isFocused to find.
        var inside = false
        composeRule.setContent {
            focus = LocalFocusManager.current
            OvenlightTheme { Box(Modifier.onFocusChanged { inside = it.hasFocus }) { LauncherView(LauncherState(apps = apps, covered = covered)) } }
        }
        composeRule.runOnIdle { repeat(3) { focus.moveFocus(FocusDirection.Next) } }
        composeRule.runOnIdle { assertTrue("uncovered, a keyboard reaches it", inside) }
        // Covered while something in it has focus, as after More, then Settings, from a keyboard.
        composeRule.runOnIdle { covered = true }
        composeRule.runOnIdle { repeat(10) { focus.moveFocus(FocusDirection.Next) } }
        composeRule.runOnIdle { assertFalse("under a screen, nothing in it takes focus", inside) }
        // Nor does TalkBack reach it.
        composeRule.onNodeWithContentDescription("More").assertDoesNotExist()
    }

    @Test
    fun testPeopleAndSharingForAConnectedOwner() {
        val presented = mutableListOf<RootSheet>()
        show(LauncherState(apps = listOf(recipes), ownerEnabled = true, ownerState = NodeState.Ready, present = { presented += it }))
        composeRule.onNodeWithContentDescription("More").performClick()
        composeRule.onNodeWithText("People & sharing").performClick()
        assertTrue(presented.single() is RootSheet.Sharing)
    }

    /**
     * Owner mode on and no app of the owner's found: always exactly one card, whatever the node,
     * the account, Tailnet Lock and the apps someone shared. None for a guest, and once an app of
     * the owner's is here, only a sign-in or an approval.
     */
    @Test
    fun testEachStateShowsItsCard() {
        val login = URI("https://login.tailscale.com/a/1")
        val failed = NodeState.Failed("Couldn’t connect.")
        val stuck = NodeState.Failed(ConnectionCopy.stuck)
        val connect = OwnerEmptyState.Connect(null)
        // owner mode, node, account, Tailnet Lock, apps, first look back: the card, written out by hand.
        data class Row(val on: Boolean, val state: NodeState, val account: Boolean, val locked: Boolean, val apps: List<WebApp>, val looked: Boolean, val card: OwnerEmptyState?)
        val rows = listOf(
            Row(false, NodeState.Idle, false, false, emptyList(), false, null),
            Row(false, NodeState.NeedsLogin(login), false, false, emptyList(), false, null),
            Row(false, NodeState.Ready, true, false, emptyList(), true, null),
            Row(true, NodeState.Idle, false, false, emptyList(), false, connect),
            Row(true, NodeState.Starting, false, false, emptyList(), false, connect),
            Row(true, NodeState.Connecting, false, false, emptyList(), false, connect),
            Row(true, NodeState.Retrying(1), false, false, emptyList(), false, connect),
            Row(true, failed, false, false, emptyList(), false, connect),
            Row(true, stuck, false, false, emptyList(), false, OwnerEmptyState.Failed(tryAgain = false)),
            Row(true, failed, false, false, listOf(guide), true, connect),
            Row(true, NodeState.NeedsLogin(login), false, false, emptyList(), false, OwnerEmptyState.Connect(login)),
            Row(true, NodeState.NeedsLogin(login), true, false, listOf(recipes), true, OwnerEmptyState.Connect(login)),
            Row(true, NodeState.AwaitingApproval, true, false, emptyList(), false, OwnerEmptyState.Approve),
            Row(true, NodeState.AwaitingApproval, true, false, listOf(recipes), false, OwnerEmptyState.Approve),
            Row(true, NodeState.Idle, true, false, emptyList(), false, OwnerEmptyState.Finding),
            Row(true, NodeState.Starting, true, false, emptyList(), false, OwnerEmptyState.Finding),
            Row(true, NodeState.Connecting, true, false, emptyList(), true, OwnerEmptyState.Finding),
            Row(true, NodeState.Retrying(2), true, false, emptyList(), false, OwnerEmptyState.Finding),
            Row(true, failed, true, false, emptyList(), true, OwnerEmptyState.Failed(tryAgain = true)),
            Row(true, stuck, true, false, emptyList(), false, OwnerEmptyState.Failed(tryAgain = false)),
            Row(true, failed, true, false, listOf(guide), false, OwnerEmptyState.Failed(tryAgain = true)),
            Row(true, failed, true, true, emptyList(), true, OwnerEmptyState.LockedOut),
            Row(true, NodeState.Ready, true, false, emptyList(), false, OwnerEmptyState.Finding),
            Row(true, NodeState.Ready, true, false, emptyList(), true, OwnerEmptyState.SignedIn),
            Row(true, NodeState.Ready, true, false, listOf(guide), true, OwnerEmptyState.SignedIn),
            Row(true, NodeState.Ready, true, true, emptyList(), true, OwnerEmptyState.LockedOut),
            Row(true, NodeState.Connecting, true, true, emptyList(), false, OwnerEmptyState.LockedOut),
            Row(true, NodeState.Ready, true, false, listOf(recipes), true, null),
            Row(true, NodeState.Ready, true, false, listOf(guide, recipes), false, null),
            Row(true, NodeState.Ready, true, true, listOf(recipes), true, null),
            Row(true, failed, false, false, listOf(recipes), false, null),
        )
        for (row in rows) assertEquals(row.toString(), row.card, OwnerEmptyState.of(row.on, row.state, row.account, row.locked, row.apps, row.looked))

        // And no combination with owner mode on and no app of the owner's goes without a card.
        val states = listOf(
            NodeState.Idle, NodeState.Starting, NodeState.Connecting, NodeState.Retrying(1), NodeState.NeedsLogin(login),
            NodeState.AwaitingApproval, NodeState.Ready, failed, stuck,
        )
        for (state in states) for (account in listOf(false, true)) for (locked in listOf(false, true))
            for (apps in listOf(emptyList(), listOf(guide))) for (looked in listOf(false, true))
                assertNotNull("$state, account: $account, locked out: $locked, apps: ${apps.map { it.name }}, looked: $looked", OwnerEmptyState.of(true, state, account, locked, apps, looked))
    }

    /**
     * Before any account, a failed or starting node's card is the sign-in, not a search: its
     * button runs Connect my computer, and busy, ignores a second tap and TalkBack's activation.
     */
    @Test
    fun testATapWhileStartingDoesNothing() {
        var signIns = 0
        var state by mutableStateOf(
            LauncherState(ownerEnabled = true, ownerState = NodeState.Failed("Couldn’t connect."), ownerWasEnabled = true, signIn = { signIns++ }),
        )
        composeRule.setContent { OvenlightTheme { LauncherView(state) } }
        composeRule.onNodeWithText("Looking for your apps…").assertDoesNotExist()
        composeRule.onNodeWithText("Connect your computers").assertIsDisplayed()
        composeRule.onNodeWithText("Connect").performClick()
        assertEquals(1, signIns)

        state = state.copy(ownerState = NodeState.Starting, signInStage = NodeManager.SignInStage.Starting)
        composeRule.checkAccessibility()
        val busy = composeRule.onNode(hasText(LauncherWelcome.starting) and hasClickAction())
        busy.assertIsNotEnabled()
        busy.performClick()
        composeRule.runOnIdle { busy.fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() }
        assertEquals("a busy button takes no second activation", 1, signIns)

        state = state.copy(signInStage = NodeManager.SignInStage.Failed)
        composeRule.onNodeWithText(LauncherWelcome.failed).assertIsDisplayed()
        composeRule.onNodeWithText("Try again").assertIsEnabled().performClick()
        assertEquals(2, signIns)
    }

    /** An owner with apps sees a card only for a step to take: a sign-in or an approval. */
    @Test
    fun testAnOwnerWithAppsSeesOnlySignInAndApproval() {
        val login = URI("https://login.tailscale.com/a/1")
        assertEquals(OwnerEmptyState.Connect(login), OwnerEmptyState.of(true, NodeState.NeedsLogin(login), hasAccount = true, lockedOut = false, listOf(recipes), looked = true))
        assertEquals("the used page is gone", OwnerEmptyState.Failed(tryAgain = true), OwnerEmptyState.of(true, NodeState.NeedsLogin(null), hasAccount = true, lockedOut = false, listOf(recipes), looked = true))
        assertEquals(OwnerEmptyState.Approve, OwnerEmptyState.of(true, NodeState.AwaitingApproval, hasAccount = true, lockedOut = false, listOf(recipes), looked = true))
        assertNull(OwnerEmptyState.of(true, NodeState.Ready, hasAccount = true, lockedOut = true, listOf(recipes), looked = true))
        assertNull(OwnerEmptyState.of(false, NodeState.NeedsLogin(login), hasAccount = false, lockedOut = false, listOf(recipes), looked = true))
    }

    @Test
    fun testTheSignedInCardsWords() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("Looking for your apps…", context.getString(R.string.launcher_finding))
        assertEquals("You’re signed in", context.getString(R.string.launcher_signed_in_title))
        assertEquals("Apps you publish on your computer show up here on their own, once it’s signed in to the same Tailscale account.", context.getString(R.string.launcher_signed_in_body))
        assertEquals("Signed in as riley@example.com", context.getString(R.string.launcher_signed_in_as, "riley@example.com"))
        assertEquals("Signed in as riley@example.com", SetUpComputer.signedIn("riley@example.com"))
        assertEquals("Signed in", SetUpComputer.signedIn)
    }

    /** Signed in and failed: the card alone says so, the pill quiet beside it, and its Try again starts the connection again through the sign-in. */
    @Test
    fun testAFailedConnectionsCardTriesAgain() {
        var signIns = 0
        var retries = 0
        show(LauncherState(ownerEnabled = true, ownerState = NodeState.Failed("Couldn’t connect."), signedInBefore = true, signIn = { signIns++ }, retry = { retries++ }))
        composeRule.onNodeWithText("Couldn’t connect").assertIsDisplayed()
        composeRule.onNodeWithText("Your apps show up here once this phone reaches Tailscale.").assertIsDisplayed()
        composeRule.onNodeWithText("Sign in again").assertDoesNotExist()
        val buttons = composeRule.onAllNodesWithText("Try again")
        assertEquals("the card's alone", 1, buttons.fetchSemanticsNodes().size)
        buttons[0].performClick()
        assertEquals(1, signIns)
        assertEquals(0, retries)
        composeRule.checkAccessibility()
    }

    /** A stuck node's card, signed in or not, offers no Try again: a restart refuses it, and only reopening Ovenlight gets past it, as the pill says. */
    @Test
    fun testAStuckConnectionsCardOffersNothing() {
        var state by mutableStateOf(LauncherState(ownerEnabled = true, ownerState = NodeState.Failed(ConnectionCopy.stuck), signedInBefore = true))
        composeRule.setContent { OvenlightTheme { LauncherView(state) } }
        for (signedIn in listOf(true, false)) {
            state = state.copy(signedInBefore = signedIn)
            composeRule.onNodeWithText(ConnectionCopy.stuckTitle).assertIsDisplayed()
            composeRule.onNodeWithText(ConnectionCopy.stuckBody).assertIsDisplayed()
            // The card is the one surface: the pill says nothing beside it.
            composeRule.onNodeWithText(ConnectionCopy.stuck).assertDoesNotExist()
            composeRule.onNodeWithText("Couldn’t connect").assertDoesNotExist()
            composeRule.onNodeWithText("Try again").assertDoesNotExist()
            composeRule.onNodeWithText(LauncherWelcome.connect).assertDoesNotExist()
        }
        composeRule.checkAccessibility()
    }

    /** The owner's empty launcher keeps the Add app slot under its card in every node state, and no footer line. */
    @Test
    fun testOwnersEmptyGrid() {
        val presented = mutableListOf<RootSheet>()
        var node by mutableStateOf<NodeState>(NodeState.Ready)
        composeRule.setContent { OvenlightTheme { LauncherView(LauncherState(ownerEnabled = true, ownerState = node, signedInBefore = true, ownerLooked = true, present = { presented += it })) } }
        composeRule.checkAccessibility()
        composeRule.onNodeWithText(LauncherWelcome.title).assertDoesNotExist()
        composeRule.onNodeWithText("Add app").performClick()
        composeRule.onNodeWithText("You’re signed in").assertIsDisplayed()
        composeRule.onNodeWithText("Set up my computer").performClick()
        assertEquals(listOf(RootSheet.AddApp, RootSheet.SetUpComputer), presented)
        val cards = mapOf(
            NodeState.Idle to "Looking for your apps…", NodeState.Starting to "Looking for your apps…", NodeState.Connecting to "Looking for your apps…",
            NodeState.Retrying(1) to "Looking for your apps…", NodeState.NeedsLogin(URI("https://login.tailscale.com/a/1")) to "Sign in again",
            NodeState.AwaitingApproval to "Approve this phone", NodeState.Failed("Couldn’t connect.") to "Couldn’t connect",
            NodeState.Failed(ConnectionCopy.stuck) to ConnectionCopy.stuckTitle,
        )
        for ((state, card) in cards) {
            node = state
            composeRule.onNodeWithText("Add app").assertIsDisplayed()
            composeRule.onNodeWithText(card).assertIsDisplayed()
            composeRule.onNodeWithText("Your apps show up here once your computer is set up.").assertDoesNotExist()
        }
    }

    /**
     * Signed in with nothing found yet: the card says the apps come on their own, names the
     * account, opens Set up my computer, and offers a different account. Before the first look,
     * it's still looking.
     */
    @Test
    fun testTheSignedInCard() {
        val presented = mutableListOf<RootSheet>()
        var switched = 0
        val account = TailnetStatus.decode(status("Running", self = """"Self":{"HostName":"phone","UserID":1},"""))
        var state by mutableStateOf(
            LauncherState(ownerEnabled = true, ownerState = NodeState.Ready, ownerStatus = account, present = { presented += it }, useDifferentAccount = { switched++ }),
        )
        composeRule.setContent { OvenlightTheme { LauncherView(state) } }
        composeRule.onNodeWithText("Looking for your apps…").assertIsDisplayed()
        composeRule.onNodeWithText("You’re signed in").assertDoesNotExist()
        state = state.copy(ownerLooked = true)
        composeRule.checkAccessibility()
        composeRule.onNodeWithText("You’re signed in").assertIsDisplayed()
        composeRule.onNodeWithText("Apps you publish on your computer show up here on their own, once it’s signed in to the same Tailscale account.").assertIsDisplayed()
        composeRule.onNodeWithText("Signed in as riley@example.com").assertIsDisplayed()
        composeRule.onNodeWithText("Set up my computer").performClick()
        assertEquals(listOf<RootSheet>(RootSheet.SetUpComputer), presented)
        composeRule.onNodeWithText("Use a different account").performClick()
        assertEquals(1, switched)
        // No account read yet, though signed in before: no footnote rather than a blank one.
        state = state.copy(ownerStatus = null, signedInBefore = true)
        composeRule.onNodeWithText("You’re signed in").assertIsDisplayed()
        composeRule.onNodeWithText("Signed in as", substring = true).assertDoesNotExist()
    }

    /** The first app of the owner's to arrive takes the card's place, and TalkBack is told it's here. */
    @Test
    fun testOnlyTheOwnersFirstAppArrivingIsAnnounced() {
        var state by mutableStateOf(LauncherState(ownerEnabled = true, ownerState = NodeState.Ready, signedInBefore = true, ownerLooked = true))
        composeRule.setContent { OvenlightTheme { LauncherView(state) } }
        composeRule.onNodeWithText("You’re signed in").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Recipe Box is on your phone").assertDoesNotExist()
        state = state.copy(apps = listOf(recipes))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("You’re signed in").assertDoesNotExist()
        tile("Recipe Box").assertIsDisplayed()
        composeRule.onNode(hasContentDescription("Recipe Box is on your phone") and SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)).assertExists()
    }

    /**
     * A ready node Tailnet Lock keeps out isn't shown as connected: the card says so, with the
     * pill quiet beside it, and how to let this phone in rather than pointing at the computers.
     * Its Try again is a pull ([NodeManager.rediscover] asks the node at once), busy while one runs.
     */
    @Test
    fun testALockedOutOwnerIsToldOnTheLauncher() {
        val lockedOut = TailnetStatus.decode(
            """{"BackendState":"Running","Health":["this node is locked out; it will not have connectivity until it is signed. For more info, see https://tailscale.com/s/locked-out"]}""",
        )
        var status by mutableStateOf(lockedOut)
        var pulls = 0
        var refreshing by mutableStateOf(false)
        composeRule.setContent {
            OvenlightTheme {
                LauncherView(LauncherState(ownerEnabled = true, ownerState = NodeState.Ready, ownerStatus = status, signedInBefore = true, ownerLooked = true, refreshing = refreshing, refresh = { pulls++ }))
            }
        }
        composeRule.checkAccessibility()
        val detail =
            "Your Tailscale network uses Tailnet Lock, so this phone can’t reach your apps until you sign it. Find it marked Locked out on the Machines page and sign it from one of your signing devices, then try again."
        assertEquals(1, composeRule.onAllNodesWithText("Locked out by Tailnet Lock").fetchSemanticsNodes().size)
        composeRule.onNodeWithText(detail).assertIsDisplayed()
        composeRule.onNodeWithText("Set up my computer").assertDoesNotExist()
        composeRule.onNodeWithText("Try again").performScrollTo().performClick()
        assertEquals(1, pulls)
        refreshing = true
        composeRule.onNodeWithText("Try again").assertIsNotEnabled()
        refreshing = false
        status = TailnetStatus.decode("""{"BackendState":"Running"}""")
        composeRule.onNodeWithText("Locked out by Tailnet Lock").assertDoesNotExist()
        composeRule.onNodeWithText(detail).assertDoesNotExist()
        composeRule.onNodeWithText("You’re signed in").assertIsDisplayed()
        composeRule.onNodeWithText("Set up my computer").assertIsDisplayed()
    }

    /**
     * A pull down on the launcher refreshes, for a guest, an owner with apps and an owner's empty
     * launcher with its card, and More's menu and TalkBack's action on it do the same. The welcome
     * has nothing to refresh.
     */
    @Test
    fun testAPullDownRefreshes() {
        var pulls = 0
        var state by mutableStateOf(LauncherState(apps = listOf(guide), memberships = listOf(membership()), refresh = { pulls++ }))
        composeRule.setContent { OvenlightTheme { LauncherView(state) } }
        for (case in listOf(state, state.copy(apps = apps, ownerEnabled = true, ownerState = NodeState.Ready), state.copy(apps = emptyList(), memberships = emptyList(), ownerEnabled = true, ownerState = NodeState.Ready, ownerLooked = true))) {
            state = case
            pulls = 0
            composeRule.onNode(hasScrollAction()).performTouchInput { swipeDown(startY = top + 10f, endY = bottom, durationMillis = 400) }
            composeRule.waitForIdle()
            assertEquals("${case.apps.map { it.name }}", 1, pulls)
            val more = composeRule.onNodeWithContentDescription("More").fetchSemanticsNode()
            more.config[SemanticsActions.CustomActions].single { it.label == "Refresh" }.action()
            assertEquals(2, pulls)
            composeRule.onNodeWithContentDescription("More").performClick()
            composeRule.onNodeWithText("Refresh").performClick()
            assertEquals(3, pulls)
            composeRule.onNodeWithText("Refresh").assertDoesNotExist()
        }
        state = LauncherState(refresh = { pulls++ })
        composeRule.onNodeWithText(LauncherWelcome.title).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("More").performClick()
        composeRule.onNodeWithText("Settings").assertIsDisplayed()
        composeRule.onNodeWithText("Refresh").assertDoesNotExist()
        assertTrue(composeRule.onNodeWithContentDescription("More").fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).isNullOrEmpty())
    }

    @Test
    fun testGridOfOwnAndSharedApps() {
        val opened = mutableListOf<WebApp>()
        show(LauncherState(apps = apps, ownerEnabled = true, ownerState = NodeState.Ready, offline = setOf(garden.id), open = { opened += it }))
        assertEquals(4, columns())
        assertEquals(null, stateOf("Recipe Box"))
        assertEquals("New", stateOf(sharedTile))
        assertEquals("Can’t be reached", stateOf("Garden Log"))
        composeRule.onNodeWithText(ConnectionCopy.sharedBy("Riley"), useUnmergedTree = true).assertExists()
        tile(sharedTile).assert(SemanticsMatcher("click label Open") { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Open" })
        tile("Recipe Box").performClick()
        assertEquals(listOf(recipes), opened)
    }

    /** With the phone offline, an offline tile tells TalkBack the phone is offline, not that its computer can't be reached. A copy's tile still names its copy. */
    @Test
    fun testAnOfflinePhonesTilesSayThePhoneIsOffline() {
        val made = Instant.now().minusSeconds(60)
        show(LauncherState(apps = apps, ownerEnabled = true, ownerState = NodeState.Ready, offline = setOf(recipes.id, garden.id), copies = mapOf(recipes.id to made), phoneOffline = true))
        assertEquals(ConnectionCopy.offlineStatus, stateOf("Garden Log"))
        assertTrue(stateOf("Recipe Box").orEmpty().startsWith("Opens a saved copy from "))
    }

    /**
     * An offline tile with no copy is only dimmed, with no grey dot on its corner; one that opens
     * its copy keeps the copy's mark. Counted in the outline color the dot was drawn in, against
     * the same tile online.
     */
    @Test
    fun testATileThatCantBeReachedDimsWithNoDot() {
        var offline by mutableStateOf(emptySet<UUID>())
        var copies by mutableStateOf(emptyMap<UUID, Instant>())
        var outline = 0
        composeRule.setContent {
            OvenlightTheme {
                outline = androidx.compose.material3.MaterialTheme.colorScheme.outline.toArgb()
                LauncherView(LauncherState(apps = listOf(garden), ownerEnabled = true, ownerState = NodeState.Ready, offline = offline, copies = copies))
            }
        }
        fun outlined(): Int {
            val pixels = composeRule.onRoot().captureToImage().asAndroidBitmap()
            var count = 0
            fun near(a: Int, b: Int) = kotlin.math.abs(a - b) <= 4
            for (x in 0 until pixels.width) for (y in 0 until pixels.height) {
                val p = pixels.getPixel(x, y)
                if (near(p shr 16 and 0xFF, outline shr 16 and 0xFF) && near(p shr 8 and 0xFF, outline shr 8 and 0xFF) && near(p and 0xFF, outline and 0xFF)) count++
            }
            return count
        }
        val online = outlined()
        offline = setOf(garden.id)
        composeRule.waitForIdle()
        assertEquals("Can’t be reached", stateOf("Garden Log"))
        val unreachable = outlined()
        copies = mapOf(garden.id to Instant.now().minusSeconds(60))
        composeRule.waitForIdle()
        val copy = outlined()
        assertTrue("no dot on the unreachable tile: $online, $unreachable", unreachable - online < 20)
        assertTrue("the copy’s mark stays: $online, $copy", copy - online > 50)
    }

    /** A confirmation's message, the warning about what the step does, scrolls when the largest text leaves it too little room. */
    @Test
    @Config(qualifiers = "w700dp-h240dp-land")
    fun testAConfirmationScrollsAtTheLargestText() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        // The longest removal: copies kept, the group link Sam joined with, and an unused invite.
        val removal = context.getString(R.string.sharing_remove_from_app_copies_message, "Sam", "Recipe Box") +
            SharingCopy.groupLinksCanceled(1) + SharingCopy.invitesCanceled(review = false, to = "Recipe Box")
        var showing by mutableStateOf(0)
        composeRule.setContent {
            OvenlightTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                    when (showing) {
                        0 -> RemoveConfirmation("Remove Sam from Recipe Box?", removal, onDismiss = {}) {}
                        else -> LeaveConfirmation("Riley", onDismiss = {}) {}
                    }
                }
            }
        }
        for ((dialog, last) in listOf(0 to removal.takeLast(24), 1 to ConnectionCopy.leaveDetail("Riley").takeLast(24))) {
            showing = dialog
            composeRule.waitForIdle()
            val message = composeRule.onNode(hasScrollAction() and hasText(last, substring = true))
            message.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
            val range = message.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            // The leave message is short enough to fit here, but sits in the same scroll.
            if (dialog == 0) assertTrue("the removal message is cut off until it scrolls", range.maxValue() > 0f)
            assertEquals("and scrolls to its last words", range.maxValue(), range.value(), 0.5f)
        }
    }

    @Test
    fun testThreeColumnsAtTheLargestFont() {
        show(LauncherState(apps = apps), fontScale = 2f)
        assertEquals(3, columns())
        tile(sharedTile).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w915dp-h412dp-land")
    fun testMoreColumnsInLandscape() {
        show(LauncherState(apps = apps))
        assertTrue((columns() ?: 0) >= 7)
    }

    /** The Pilot Light card says what was missed, opens Pilot Light on its own, and can be closed. */
    @Test
    fun testThePilotLightCard() {
        val presented = mutableListOf<RootSheet>()
        var shown = 0
        var closed = false
        val line = PilotLightCopy.cardWaited("Sam", 720, "Recipe Box")
        show(
            LauncherState(
                apps = listOf(recipes), ownerEnabled = true, ownerState = NodeState.Ready, present = { presented += it }, pilotLightCard = line,
                pilotLightCardShown = { shown++ }, closePilotLightCard = { closed = true },
            ),
        )
        composeRule.onNodeWithText("Pilot Light").assertIsDisplayed()
        composeRule.onNodeWithText(line).assertIsDisplayed()
        assertEquals(1, shown)
        composeRule.onNodeWithText("See Pilot Light").performClick()
        assertEquals(listOf(SettingsPage.PilotLight), (presented.single() as RootSheet.Settings).pages.toList())
        composeRule.onNodeWithContentDescription("Close").performClick()
        assertTrue(closed)
    }

    @Test
    fun testConnectCard() {
        val presented = mutableListOf<RootSheet>()
        val login = URI("https://login.tailscale.com/a/abc123")
        show(LauncherState(apps = listOf(recipes), ownerEnabled = true, ownerState = NodeState.NeedsLogin(login), present = { presented += it }))
        composeRule.onNodeWithText("Connect your computers").assertIsDisplayed()
        composeRule.onNodeWithText("Connect").performClick()
        assertEquals(listOf<RootSheet>(RootSheet.Login(login)), presented)
    }

    /** Before a sign-in, the Connect card's I have an invite instead turns owner mode off and, back on the welcome screen, opens Join with invite. */
    @Test
    fun testTheConnectCardHasAWayBack() {
        val presented = mutableListOf<RootSheet>()
        var stopped = 0
        show(LauncherState(ownerEnabled = true, ownerState = NodeState.NeedsLogin(URI("https://login.tailscale.com/a/abc123")), stopOwner = { stopped++ }, present = { presented += it }))
        composeRule.onNodeWithText("Not now").assertDoesNotExist()
        composeRule.onNodeWithText("I have an invite instead").performClick()
        assertEquals(1, stopped)
        assertTrue(presented.single() is RootSheet.Join)
    }

    /** Someone with shared apps who turned it on only undoes it, and found apps going are confirmed first, as in Settings. */
    @Test
    fun testTheConnectCardsWayBackWithAppsAlreadyHere() {
        val presented = mutableListOf<RootSheet>()
        var stopped = 0
        val login = NodeState.NeedsLogin(URI("https://login.tailscale.com/a/abc123"))
        var state by mutableStateOf(LauncherState(apps = listOf(guide), memberships = listOf(membership()), ownerEnabled = true, ownerState = login, stopOwner = { stopped++ }, present = { presented += it }))
        composeRule.setContent { OvenlightTheme { LauncherView(state) } }
        composeRule.onNodeWithText("I have an invite instead").assertDoesNotExist()
        composeRule.onNodeWithText("Not now").performClick()
        assertEquals(1, stopped)
        assertTrue(presented.isEmpty())
        state = state.copy(apps = listOf(guide, recipes))
        composeRule.onNodeWithText("Not now").performClick()
        assertEquals("only after the confirmation", 1, stopped)
        composeRule.onNodeWithText("Stop using your own computers?").assertIsDisplayed()
        composeRule.onNodeWithText("Stop using my own computers").performClick()
        assertEquals(2, stopped)
        assertTrue(presented.isEmpty())
        state = state.copy(signedInBefore = true)
        composeRule.onNodeWithText("Not now").assertDoesNotExist()
    }

    /** A phone that was connected, and didn't sign out, says its sign-in ended rather than greeting the owner again. */
    @Test
    fun testAnEndedSignInSaysSo() {
        val presented = mutableListOf<RootSheet>()
        val login = URI("https://login.tailscale.com/a/abc123")
        show(LauncherState(apps = listOf(recipes), ownerEnabled = true, ownerState = NodeState.NeedsLogin(login), signedInBefore = true, present = { presented += it }))
        composeRule.onNodeWithText("Sign in again").assertIsDisplayed()
        composeRule.onNodeWithText("This phone’s Tailscale sign-in ended. Sign in again to reach your computers.").assertIsDisplayed()
        composeRule.onNodeWithText("Connect your computers").assertDoesNotExist()
        composeRule.onNodeWithText("Sign in").performClick()
        assertEquals(listOf<RootSheet>(RootSheet.Login(login)), presented)
    }

    @Test
    @Config(qualifiers = "+night")
    fun testApproveCard() {
        val presented = mutableListOf<RootSheet>()
        show(LauncherState(ownerEnabled = true, ownerState = NodeState.AwaitingApproval, deviceName = "ovenlight-k2x9", present = { presented += it }))
        composeRule.onNodeWithText("Approve this phone").assertIsDisplayed()
        composeRule.onNodeWithText("find ovenlight-k2x9,", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Open Machines page").performClick()
        assertEquals(listOf<RootSheet>(RootSheet.Approve), presented)
    }

    /**
     * Needing approval under the wrong account, the card signs out back to the Connect card,
     * asking first when it would take the apps found on the owner's computers, as Sign out does.
     * Apps added by hand and shared apps stay.
     */
    @Test
    fun testADifferentAccountAsksFirstWhenFoundAppsWouldGo() {
        var switched = 0
        val byHand = WebApp(name = "Notes", startURL = URI("https://notes.tail1.ts.net/"))
        var state by mutableStateOf(LauncherState(ownerEnabled = true, ownerState = NodeState.AwaitingApproval, deviceName = "ovenlight-k2x9", useDifferentAccount = { switched++ }))
        composeRule.setContent { OvenlightTheme { LauncherView(state) } }
        composeRule.onNodeWithText("Use a different account").performClick()
        assertEquals(1, switched)
        state = state.copy(apps = listOf(guide, byHand), memberships = listOf(membership()))
        composeRule.onNodeWithText("Use a different account").performClick()
        assertEquals(2, switched)
        state = state.copy(apps = listOf(guide, byHand, recipes))
        composeRule.onNodeWithText("Use a different account").performClick()
        assertEquals("only after the confirmation", 2, switched)
        composeRule.onNodeWithText("Sign out of your computers?").assertIsDisplayed()
        composeRule.onNode(hasText("Sign out") and hasAnyAncestor(isDialog())).performClick()
        assertEquals(3, switched)
    }

    /** Over an open app, the approval card offers only Back to apps, on both phones. */
    @Test
    fun testTheApprovalOverAnAppOffersNoDifferentAccount() {
        composeRule.setContent { OvenlightTheme { NodeActionCard(recipes, NodeActionOverlay.Action.OwnerApproval, "pixel-9", {}, {}, {}) } }
        composeRule.onNodeWithText("Back to apps").assertIsDisplayed()
        composeRule.onNodeWithText("Use a different account").assertDoesNotExist()
    }

    /** Android only: over an app, the sign-in is busy while its page opens, as the launcher's card is, and takes no tap. */
    @Test
    fun testACoversSignInIsBusyWhileItsPageOpens() {
        var connects = 0
        var busy by mutableStateOf(true)
        composeRule.setContent { OvenlightTheme { NodeActionCard(recipes, NodeActionOverlay.Action.SignIn, "pixel-9", { connects++ }, {}, {}, busy = busy) } }
        val button = composeRule.onNode(hasText(LauncherWelcome.starting) and hasClickAction())
        button.assertIsNotEnabled()
        button.performClick()
        assertEquals(0, connects)
        busy = false
        composeRule.onNodeWithText(LauncherWelcome.starting).assertDoesNotExist()
        composeRule.onNode(hasText("Sign in") and hasClickAction()).assertIsEnabled().performClick()
        assertEquals(1, connects)
    }

    /**
     * Once Tailscale's page has closed on a sign-in it took, the welcome's and the Connect card's
     * busy button says Connecting, as a node that is connecting does; past the mark, Couldn't
     * connect over an app says what the load error does.
     */
    @Test
    fun testALandedSignInSaysConnecting() {
        val landed = LauncherState(ownerEnabled = true, ownerState = NodeState.NeedsLogin(null), signInStage = NodeManager.SignInStage.Starting)
        var state by mutableStateOf(landed)
        var cover by mutableStateOf(false)
        composeRule.setContent {
            OvenlightTheme {
                if (cover) NodeActionCard(recipes, NodeActionOverlay.Action.Failed(ConnectionCopy.couldNotConnect), "pixel-9", {}, {}, {}) else LauncherView(state)
            }
        }
        for ((place, shown) in listOf("the welcome" to landed, "the Connect card" to landed.copy(ownerWasEnabled = true))) {
            state = shown
            composeRule.onNode(hasText(ConnectionCopy.connecting) and hasClickAction()).assertIsNotEnabled()
            composeRule.onNodeWithText(LauncherWelcome.starting).assertDoesNotExist()
            state = shown.copy(ownerState = NodeState.Starting)
            composeRule.onNode(hasText(LauncherWelcome.starting) and hasClickAction()).assertIsNotEnabled()
            assertTrue(place, composeRule.onAllNodes(hasText(ConnectionCopy.connecting) and hasClickAction()).fetchSemanticsNodes().isEmpty())
        }
        cover = true
        composeRule.onNodeWithText("Check that your phone is online, then try again.").assertIsDisplayed()
    }

    @Test
    fun testPendingInvites() {
        val presented = mutableListOf<RootSheet>()
        val joining = invite("i1", "House Guide")
        val failed = invite("i2", "Book Club")
        show(
            LauncherState(
                memberships = listOf(membership(joining, failed)),
                phases = mapOf(JoinKey(joining) to JoinPhase.Joining, JoinKey(failed) to JoinPhase.Failed(JoinError.Network)),
                present = { presented += it },
            ),
        )
        composeRule.onNodeWithText(LauncherWelcome.title).assertDoesNotExist()
        composeRule.onNodeWithText(ConnectionCopy.joining("Riley", "House Guide"), substring = true).assertIsDisplayed()
        composeRule.onNodeWithText(JoinError.Network.title("Riley", "Book Club"), substring = true).assertIsDisplayed().performClick()
        assertEquals(failed, (presented.single() as RootSheet.Join).request.invite?.getOrNull())
    }

    /** TalkBack hears the pill as it changes, as it hears a sharing error ([SharingError]). */
    private fun assertAnnounced(text: String) {
        composeRule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite) and hasAnyDescendant(hasText(text))).assertExists()
    }

    @Test
    fun testStatusPillConnecting() {
        show(LauncherState(apps = listOf(recipes), ownerEnabled = true, ownerState = NodeState.Connecting))
        composeRule.onNodeWithText(ConnectionCopy.connecting).assertIsDisplayed()
        // As on the iPhone, connecting stays quiet.
        composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).assertDoesNotExist()
    }

    /** With no network the pill says the phone is offline, without a spinner, though the node still reads ready, a guest's launcher passes it idle, or a failure's Try again couldn't help. A stuck node still says so. */
    @Test
    fun testThePillSaysOfflineWhateverTheNodeLastSaid() {
        var node by mutableStateOf<NodeState>(NodeState.Connecting)
        composeRule.setContent { OvenlightTheme { LauncherView(LauncherState(apps = listOf(recipes), ownerEnabled = true, ownerState = node, phoneOffline = true)) } }
        for (state in listOf(NodeState.Connecting, NodeState.Ready, NodeState.Idle, NodeState.Failed(ConnectionCopy.couldNotStart))) {
            node = state
            composeRule.onNodeWithText(ConnectionCopy.offlineStatus).assertIsDisplayed()
            composeRule.onNodeWithText(ConnectionCopy.connecting).assertDoesNotExist()
            // Nor does TalkBack hear the failure it hides, or its Try again.
            composeRule.onNodeWithText(ConnectionCopy.couldNotStart).assertDoesNotExist()
            composeRule.onNodeWithText("Try again").assertDoesNotExist()
            composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).assertDoesNotExist()
        }
        node = NodeState.Failed(ConnectionCopy.stuck)
        composeRule.onNodeWithText(ConnectionCopy.stuck).assertIsDisplayed()
    }

    /** One card, one action: beside a card about a problem the pill says nothing, unless the phone is offline. */
    @Test
    fun testThePillKeepsQuietBesideACard() {
        var state by mutableStateOf(LauncherState(ownerEnabled = true, ownerState = NodeState.Failed(ConnectionCopy.couldNotStart), signedInBefore = true))
        composeRule.setContent { OvenlightTheme { LauncherView(state) } }
        composeRule.onNodeWithText("Couldn’t connect").assertIsDisplayed()
        composeRule.onNodeWithText(ConnectionCopy.couldNotStart).assertDoesNotExist()
        composeRule.onAllNodesWithText("Try again").assertCountEquals(1)
        state = state.copy(phoneOffline = true)
        composeRule.onNodeWithText(ConnectionCopy.offlineStatus).assertIsDisplayed()
        // Beside a stuck node's card too.
        state = state.copy(ownerState = NodeState.Failed(ConnectionCopy.stuck))
        composeRule.onNodeWithText(ConnectionCopy.stuckTitle).assertIsDisplayed()
        composeRule.onNodeWithText(ConnectionCopy.offlineStatus).assertIsDisplayed()
        state = state.copy(phoneOffline = false)
        composeRule.onNodeWithText(ConnectionCopy.offlineStatus).assertDoesNotExist()
    }

    @Test
    fun testStatusPillFailure() {
        var retried = false
        show(LauncherState(apps = listOf(recipes), ownerEnabled = true, ownerState = NodeState.Failed(ConnectionCopy.couldNotStart), retry = { retried = true }))
        composeRule.onNodeWithText(ConnectionCopy.connecting).assertDoesNotExist()
        // TalkBack reads the "Try again" it shows.
        composeRule.onNodeWithText(ConnectionCopy.couldNotStart).assertIsDisplayed().assert(hasText("Try again")).performClick()
        assertAnnounced(ConnectionCopy.couldNotStart)
        assertTrue(retried)
    }

    /**
     * As on the iPhone: the failed pill's Try again takes a tap 48 dp tall, though the pill draws
     * smaller. Its touch bounds are the frame TalkBack gives it too.
     */
    @Test
    fun testTheFailedPillsTryAgainTakesAWholeTap() {
        show(LauncherState(apps = listOf(recipes), ownerEnabled = true, ownerState = NodeState.Failed(ConnectionCopy.couldNotStart), retry = {}))
        val retry = composeRule.onNode(hasText(ConnectionCopy.couldNotStart) and hasClickAction()).fetchSemanticsNode().touchBoundsInRoot
        val tall = with(composeRule.density) { retry.height.toDp() }
        assertTrue("Try again takes a tap $tall tall", tall >= 48.dp)
    }

    /**
     * As on the iPhone: the top bar's failure is said as it shows, and not while a screen or an
     * app covers the launcher (testTheLauncherIsQuietUnderAScreen). The iPhone keeps it unsaid
     * under its other sheets too, Add App and sign-in, which here are a dialog and a Custom Tab.
     * Under the lock the launcher isn't there at all (testUnderTheLockOnlyTheLockScreenIsInReach).
     */
    @Test
    fun testAFailedPillIsSaidWhileTheLauncherShows() {
        var ownerState by mutableStateOf<NodeState>(NodeState.Connecting)
        var covered by mutableStateOf(false)
        composeRule.setContent {
            OvenlightTheme { LauncherView(LauncherState(apps = listOf(recipes), ownerEnabled = true, ownerState = ownerState, covered = covered, retry = {})) }
        }
        composeRule.runOnIdle { ownerState = NodeState.Failed(ConnectionCopy.couldNotStart) }
        assertAnnounced(ConnectionCopy.couldNotStart)

        composeRule.runOnIdle { ownerState = NodeState.Connecting; covered = true }
        composeRule.runOnIdle { ownerState = NodeState.Failed(ConnectionCopy.couldNotStart) }
        composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).assertDoesNotExist()
    }

    /**
     * The top bar's failure and the invites banner's go unsaid under Settings, People & Sharing,
     * an app's People, Share and a Join screen, as under an open app. Once the launcher shows,
     * their later changes are said, but not a failure that began under the screen.
     */
    @Test
    fun testTheLauncherIsQuietUnderAScreen() {
        assertFalse(LauncherState.covered(null, null))
        assertTrue(LauncherState.covered(null, recipes))
        val screens = listOf(RootSheet.Settings(), RootSheet.Sharing(), RootSheet.People("m1", "notes"), RootSheet.Share, RootSheet.Join(JoinRequest()))
        for (screen in screens) assertTrue("said under ${screen.id}", LauncherState.covered(screen, null))
    }

    /**
     * The banner says why a join stopped as that shows. A name taken is left to its alert, which
     * says it, and a join under way to its spinner. Covered by the join's own screen, which says
     * why, the banner is out of reach (testAFailedPillIsSaidWhileTheLauncherShows).
     */
    @Test
    fun testTheBannerSaysWhyAJoinStoppedAndLeavesANameTakenOneToItsAlert() {
        val joining = invite("i1", "House Guide")
        val failed = invite("i2", "Book Club")
        val taken = invite("i3", "Garden Log")
        show(
            LauncherState(
                memberships = listOf(membership(joining, failed, taken)),
                phases = mapOf(JoinKey(joining) to JoinPhase.Joining, JoinKey(failed) to JoinPhase.Failed(JoinError.Network), JoinKey(taken) to JoinPhase.NameTaken("Sam")),
            ),
        )
        fun live(text: String) = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite) and hasText(text, substring = true)
        composeRule.onNode(live(JoinError.Network.title("Riley", "Book Club"))).assertExists()
        composeRule.onNodeWithText(ConnectionCopy.nameTakenTitle, substring = true).assertIsDisplayed()
        composeRule.onNode(live(ConnectionCopy.nameTakenTitle)).assertDoesNotExist()
        composeRule.onNode(live(ConnectionCopy.joining("Riley", "House Guide"))).assertDoesNotExist()
    }

    /** These screens' titles are headings, as every other screen's are, for TalkBack's headings navigation. */
    @Test
    fun testTitlesAreHeadings() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var screen by mutableStateOf(0)
        composeRule.setContent {
            OvenlightTheme {
                when (screen) {
                    0 -> JoinFlowScreen(JoinRequest(Result.failure(InviteLink.ParseError.NotAnInvite)), JoinState(), onClose = {})
                    1 -> NodeActionCard(recipes, NodeActionOverlay.Action.SignIn, "pixel-9", {}, {}, {})
                    else -> PilotLightScreen(PilotLightScreenState(), onBack = {})
                }
            }
        }
        val titles = listOf(context.getString(R.string.join_cant_use), ConnectionCopy.signIn(toOpen = recipes.name), PilotLightCopy.HEADLINE)
        for ((index, title) in titles.withIndex()) {
            composeRule.runOnIdle { screen = index }
            composeRule.onNode(hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading), useUnmergedTree = true).assertExists(title)
        }
    }

    /**
     * Under the lock, TalkBack and a keyboard reach only the lock screen: the launcher is out of
     * the activity's window, and back in it with the unlock.
     */
    @Test
    fun testUnderTheLockOnlyTheLockScreenIsInReach() {
        // A fresh install starts unlocked, as after a launch unlocked.
        var saved = false
        val lock = LockManager(MemoryStore(), hasSavedData = { saved }, now = { 0L })
        saved = true
        val unlock = stringResourceText(R.string.lock_unlock)
        composeRule.setContent { OvenlightTheme { LockGate(lock, onUnlock = {}) { LauncherView(LauncherState(apps = apps)) } } }
        composeRule.onNodeWithContentDescription("More").assertExists()
        composeRule.onNodeWithText(unlock).assertDoesNotExist()

        composeRule.runOnIdle { lock.lock() }
        composeRule.onNodeWithText(unlock).assertExists()
        composeRule.onNodeWithContentDescription("More").assertDoesNotExist()
        composeRule.onNodeWithContentDescription(sharedTile, substring = true).assertDoesNotExist()

        runBlocking { lock.unlock(object : Authenticator { override suspend fun authenticate() = Authenticator.Result.Success }) }
        composeRule.onNodeWithContentDescription("More").assertExists()
    }

    private fun stringResourceText(id: Int) = ApplicationProvider.getApplicationContext<Context>().getString(id)

    /** Stuck, a retry does nothing, so the pill offers none, nor does the card over an app (below), and the message is whole even on a narrow phone. */
    @Test
    @Config(qualifiers = "w280dp-h915dp")
    fun testTheStuckStateOffersNoRetryAndKeepsItsMessage() {
        show(LauncherState(apps = listOf(recipes), ownerEnabled = true, ownerState = NodeState.Failed(ConnectionCopy.stuck)))
        val pill = composeRule.onNodeWithText(ConnectionCopy.stuck).assertIsDisplayed().assert(hasClickAction().not())
        composeRule.onNodeWithText("Try again").assertDoesNotExist()
        val layouts = mutableListOf<TextLayoutResult>()
        pill.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        assertFalse("the message is cut short", layouts.single().hasVisualOverflow)
    }

    /** A failed start with a Try again keeps its message whole on a narrow phone, wrapped, as the stuck one does. */
    @Test
    @Config(qualifiers = "w280dp-h915dp")
    fun testTheFailedPillWrapsItsMessageRatherThanDroppingIt() {
        show(LauncherState(apps = listOf(recipes), ownerEnabled = true, ownerState = NodeState.Failed(ConnectionCopy.couldNotStart)))
        val message = composeRule.onNodeWithText(ConnectionCopy.couldNotStart, useUnmergedTree = true).assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        message.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        assertFalse("the message is cut short beside Try again", layouts.single().hasVisualOverflow)
    }

    @Test
    fun testTheStuckCardOverAnAppOffersNoRetry() {
        composeRule.setContent {
            OvenlightTheme { NodeActionCard(recipes, NodeActionOverlay.Action.Failed(ConnectionCopy.stuck), "pixel-9", {}, {}, {}) }
        }
        composeRule.onNodeWithText(ConnectionCopy.stuckTitle).assertIsDisplayed()
        composeRule.onNodeWithText(ConnectionCopy.stuckBody).assertIsDisplayed()
        composeRule.onNodeWithText("Try again").assertDoesNotExist()
    }

    @Test
    fun testNoPillWhenConnectedOrOff() {
        show(LauncherState(apps = listOf(recipes), ownerEnabled = false, ownerState = NodeState.Idle))
        composeRule.onNodeWithText(ConnectionCopy.connecting).assertDoesNotExist()
        composeRule.onNodeWithText("Try again").assertDoesNotExist()
    }

    /** A tile's touch-and-hold menu says what its badge means, and only when it has one, in the words TalkBack reads for the tile. */
    @Test
    fun testAPreviewSaysWhatItsTilesBadgeMeans() {
        val now = Instant.now()
        val made = now.minusSeconds(60)
        val cant = "Can’t be reached"
        assertEquals(ConnectionCopy.opensCopy(made, now, hours24 = false), ConnectionCopy.badge(true, made, phoneOffline = true, cant, hours24 = false, now = now))
        assertEquals(cant, ConnectionCopy.badge(true, null, phoneOffline = false, cant, hours24 = false, now = now))
        assertEquals("the phone is what’s offline", "Offline", ConnectionCopy.badge(true, null, phoneOffline = true, cant, hours24 = false, now = now))
        assertNull("no badge on the tile", ConnectionCopy.badge(false, made, phoneOffline = false, cant, hours24 = false, now = now))
        var state by mutableStateOf(LauncherState(apps = apps, ownerEnabled = true, ownerState = NodeState.Ready, offline = setOf(garden.id)))
        composeRule.setContent { OvenlightTheme { LauncherView(state) } }
        tile("Recipe Box").performTouchInput { longClick() }
        composeRule.onNodeWithText(recipes.host).assertIsDisplayed()
        composeRule.onNodeWithText(cant).assertDoesNotExist()
        state = state.copy(covered = true)
        composeRule.waitForIdle()
        state = state.copy(covered = false)
        tile("Garden Log").performTouchInput { longClick() }
        composeRule.onNodeWithText(cant).assertIsDisplayed()
        state = state.copy(phoneOffline = true)
        composeRule.onNode(hasText("Offline") and hasAnyAncestor(isPopup())).assertIsDisplayed()
    }

    @Test
    fun testMenuForAnOwnApp() {
        show(LauncherState(apps = apps))
        tile("Recipe Box").performTouchInput { longClick() }
        composeRule.onNodeWithText(recipes.host).assertIsDisplayed()
        for (item in listOf("Rename", "Refresh icon", "Clear app data", "Remove app")) composeRule.onNodeWithText(item).assertIsDisplayed()
        composeRule.onNodeWithText("Add to Home screen").assertDoesNotExist()
        composeRule.onNodeWithText(ConnectionCopy.reportProblem).assertDoesNotExist()
        composeRule.onNodeWithText(ConnectionCopy.leaveApps("Riley")).assertDoesNotExist()
    }

    @Test
    fun testMenuSharesAShareableApp() {
        val shareable = AdminApp("recipe-box", "Recipe Box", recipes.startURL.toString(), online = true, shareable = true, guests = 1)
        val sam = AdminGuest("n1", "p1", "Sam", "recipe-box", claimedAt = Instant.ofEpochSecond(1_000))
        val machine = OwnerSharing.Machine(recipes.host, listOf(shareable), AdminGuestList(guests = listOf(sam)))
        var refreshed = 0
        var shared: AdminApp? = null
        val presented = mutableListOf<RootSheet>()
        show(
            LauncherState(
                apps = apps, sharing = { if (it.id == recipes.id) machine to shareable else null }, refreshSharing = { refreshed += 1 },
                share = { _, app -> shared = app }, present = { presented += it },
            ),
        )
        tile("Recipe Box").performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertEquals("the menu brings its Share and People up to date", 1, refreshed)
        composeRule.onNodeWithText("Share").performClick()
        assertEquals(shareable, shared)
        tile("Recipe Box").performTouchInput { longClick() }
        composeRule.onNodeWithText("People (1)").performClick()
        assertEquals(RootSheet.People(machine.id, "recipe-box"), presented.single())
        tile(sharedTile).performTouchInput { longClick() }
        composeRule.onNodeWithText("Share").assertDoesNotExist()
    }

    /** A tile's menu keeps its order: Rename, Refresh icon, then sharing, then Clear app data and Remove app. */
    @Test
    fun testATilesMenuKeepsItsOrder() {
        val shareable = AdminApp("recipe-box", "Recipe Box", recipes.startURL.toString(), online = true, shareable = true, guests = 1)
        val machine = OwnerSharing.Machine(recipes.host, listOf(shareable), AdminGuestList(guests = listOf(AdminGuest("n1", "p1", "Sam", "recipe-box", claimedAt = Instant.ofEpochSecond(1_000)))))
        show(LauncherState(apps = apps, sharing = { if (it.id == recipes.id) machine to shareable else null }))
        tile("Recipe Box").performTouchInput { longClick() }
        val tops = listOf("Rename", "Refresh icon", "Share", "People (1)", "Clear app data", "Remove app").map { item ->
            item to composeRule.onNode(hasText(item) and hasAnyAncestor(isPopup())).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        }
        for ((above, below) in tops.zipWithNext()) assertTrue("${above.first} isn't above ${below.first}", above.second < below.second)
    }

    @Test
    fun testMenuSaysHowToMakeAnAppShareable() {
        val unshared = AdminApp("recipe-box", "Recipe Box", recipes.startURL.toString(), online = true, shareable = false)
        val machine = OwnerSharing.Machine(recipes.host, listOf(unshared))
        show(LauncherState(apps = apps, sharing = { if (it.id == recipes.id) machine to unshared else null }))
        tile("Recipe Box").performTouchInput { longClick() }
        composeRule.onNodeWithText("Not shared yet. Set it up on your computer.", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("People", substring = true).assertDoesNotExist()
    }

    /**
     * Share stays in the menu of an app that isn't shareable, enabled, and opens the screen with
     * the one command that starts sharing on its computer; Close goes back to the launcher.
     */
    @Test
    fun testShareOnAnAppThatIsntShareableOpensTheCommand() {
        val unshared = AdminApp("recipe-box", "Recipe Box", recipes.startURL.toString(), online = true, shareable = false)
        val machine = OwnerSharing.Machine(recipes.host, listOf(unshared))
        var sheet by mutableStateOf<RootSheet?>(null)
        composeRule.setContent {
            OvenlightTheme {
                LauncherView(LauncherState(apps = apps, present = { sheet = it }, sharing = { if (it.id == recipes.id) machine to unshared else null }))
                // As the screen layer shows it.
                (sheet as? RootSheet.ShareSetUp)?.let { ShareSetUpScreen(it.appName, it.slug, onClose = { sheet = null }) }
            }
        }
        tile("Recipe Box").performTouchInput { longClick() }
        composeRule.onNode(hasText("Share") and hasClickAction()).assertIsEnabled().performClick()
        assertEquals(RootSheet.ShareSetUp("Recipe Box", "recipe-box"), sheet)
        composeRule.onNodeWithText("Share Recipe Box").assertIsDisplayed()
        composeRule.onNodeWithText("ovenlight share recipe-box").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Close").performClick()
        composeRule.onNodeWithText("Share Recipe Box").assertDoesNotExist()
    }

    @Test
    fun testMenuForASharedApp() {
        var reported: WebApp? = null
        var left: String? = null
        // Riley's second app here, so Leave does more than Remove app (see AppMenuPlanTests).
        val notes = WebApp(name = "Notes", startURL = URI("https://notes.tail2.ts.net/"), membershipID = "m1", sharedBy = "Riley")
        show(
            LauncherState(
                apps = apps + notes, memberships = listOf(membership()), leave = { left = it },
                problemReport = { reported = it; null },
            ),
        )
        tile(sharedTile).performTouchInput { longClick() }
        composeRule.onNodeWithText(ConnectionCopy.sharedBy("Riley")).assertIsDisplayed()
        composeRule.onNodeWithText(ConnectionCopy.reportProblem).performClick()
        assertEquals(guide, reported)
        tile(sharedTile).performTouchInput { longClick() }
        composeRule.onNodeWithText(ConnectionCopy.leaveApps("Riley")).performClick()
        composeRule.onNodeWithText(ConnectionCopy.leaveTitle("Riley")).assertIsDisplayed()
        composeRule.onNodeWithText(ConnectionCopy.leaveDetail("Riley")).assertIsDisplayed()
        composeRule.onNodeWithText("Leave").performClick()
        assertEquals("m1", left)
    }

    @Test
    fun testRemoveAsks() {
        val removed = mutableListOf<UUID>()
        show(LauncherState(apps = apps, remove = { removed += it }))
        tile(sharedTile).performTouchInput { longClick() }
        composeRule.onNodeWithText("Remove app").performClick()
        composeRule.onNodeWithText("Remove House Guide?").assertIsDisplayed()
        composeRule.onNodeWithText(ConnectionCopy.removeSharedDetail("Riley")).assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").performClick()
        assertTrue(removed.isEmpty())
        tile("Recipe Box").performTouchInput { longClick() }
        composeRule.onNodeWithText("Remove app").performClick()
        composeRule.onNodeWithText(
            "This removes the app from Ovenlight and deletes everything it stored on this phone. It won’t come back on its own. Add it again with Add app.",
        ).assertIsDisplayed()
        composeRule.onNodeWithText("Remove app").performClick()
        assertEquals(listOf(recipes.id), removed)
    }

    @Test
    fun testClearAppDataAsks() {
        val cleared = mutableListOf<UUID>()
        show(LauncherState(apps = apps, clearData = { cleared += it }))
        tile("Garden Log").performTouchInput { longClick() }
        composeRule.onNodeWithText("Clear app data").performClick()
        composeRule.onNodeWithText("Clear Garden Log’s data?").assertIsDisplayed()
        composeRule.onNodeWithText("Clear app data").performClick()
        assertEquals(listOf(garden.id), cleared)
    }

    @Test
    fun testRename() {
        val renamed = mutableListOf<Pair<UUID, String>>()
        show(LauncherState(apps = apps, rename = { id, name -> renamed += id to name }))
        tile("Recipe Box").performTouchInput { longClick() }
        composeRule.onNodeWithText("Rename").performClick()
        composeRule.onNodeWithText("Rename app").assertIsDisplayed()
        val field = composeRule.onNode(hasSetTextAction())
        field.performTextReplacement("   ")
        composeRule.onNodeWithText("Save").assertIsNotEnabled()
        field.performTextReplacement(" Kitchen ")
        composeRule.onNodeWithText("Save").performClick()
        assertEquals(listOf(recipes.id to "Kitchen"), renamed)
    }

    /** Android only: an app a link opens over the launcher takes its open dialog or menu away, which would stay on top of it. */
    @Test
    fun testCoveringTheLauncherClosesItsDialogs() {
        var covered by mutableStateOf(false)
        composeRule.setContent { OvenlightTheme { LauncherView(LauncherState(apps = apps, covered = covered)) } }
        tile("Recipe Box").performTouchInput { longClick() }
        composeRule.onNodeWithText("Remove app").performClick()
        composeRule.onNodeWithText("Remove Recipe Box?").assertIsDisplayed()
        composeRule.runOnIdle { covered = true }
        composeRule.onNodeWithText("Remove Recipe Box?").assertDoesNotExist()
        // And a tile's menu, and More's.
        composeRule.runOnIdle { covered = false }
        tile("Recipe Box").performTouchInput { longClick() }
        composeRule.onNodeWithText("Rename").assertIsDisplayed()
        composeRule.runOnIdle { covered = true }
        composeRule.onNodeWithText("Rename").assertDoesNotExist()
        composeRule.runOnIdle { covered = false }
        composeRule.onNodeWithContentDescription("More").performClick()
        composeRule.onNodeWithText("Settings").assertIsDisplayed()
        composeRule.runOnIdle { covered = true }
        composeRule.onNodeWithText("Settings").assertDoesNotExist()
    }

    @Test
    fun testReorderActions() {
        val moves = mutableListOf<Pair<UUID, Int>>()
        show(LauncherState(apps = apps, move = { id, index -> moves += id to index }))
        fun actions(description: String) = tile(description).fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty()
        assertEquals(listOf("Move after House Guide"), actions("Recipe Box").map { it.label })
        val middle = actions(sharedTile)
        assertEquals(listOf("Move before Recipe Box", "Move after Garden Log"), middle.map { it.label })
        assertEquals(listOf("Move before House Guide"), actions("Garden Log").map { it.label })
        composeRule.runOnUiThread { middle[1].action() }
        assertEquals(listOf(guide.id to 2), moves)
        val item = tile("Garden Log").fetchSemanticsNode().config.getOrNull(SemanticsProperties.CollectionItemInfo)
        assertEquals(0 to 2, item?.rowIndex to item?.columnIndex)
    }

    /** Shows the grid with a list the moves change, as the registry's does. */
    private fun showMovable(moves: MutableList<Pair<UUID, Int>>): () -> List<WebApp> {
        var order by mutableStateOf(apps)
        composeRule.setContent {
            OvenlightTheme {
                LauncherView(LauncherState(apps = order, move = { id, index -> moves += id to index; order = HomeReorder.moving(order, id, index) { it.id } }))
            }
        }
        return { order }
    }

    /** Holds [from], then drags it to [to] in ten steps [stepMillis] apart and lets go. */
    private fun drag(from: String, to: String, stepMillis: Long) {
        val start = tile(from).fetchSemanticsNode().boundsInRoot.center
        val end = tile(to).fetchSemanticsNode().boundsInRoot.center
        tile(from).performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            for (step in 1..10) moveBy(Offset((end.x - start.x) / 10, (end.y - start.y) / 10), delayMillis = stepMillis)
            up()
        }
        composeRule.waitForIdle()
    }

    @Test
    fun testDragMovesAnApp() {
        val moves = mutableListOf<Pair<UUID, Int>>()
        val order = showMovable(moves)
        drag("Recipe Box", "Garden Log", stepMillis = 30)
        assertEquals(listOf(recipes.id to 2), moves)
        assertEquals(listOf(guide, garden, recipes), order())
    }

    @Test
    fun testADropLandsWhereReleasedWithoutResting() {
        val moves = mutableListOf<Pair<UUID, Int>>()
        val order = showMovable(moves)
        drag("Garden Log", "Recipe Box", stepMillis = 5)
        assertEquals(listOf(garden.id to 0), moves)
        assertEquals(listOf(garden, recipes, guide), order())
    }

    @Test
    fun testADropOnItsOwnSlotKeepsTheOrder() {
        val moves = mutableListOf<Pair<UUID, Int>>()
        val order = showMovable(moves)
        tile("Recipe Box").performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveBy(Offset(viewConfiguration.touchSlop * 2, 0f), delayMillis = 30)
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf(recipes.id to 0), moves)
        assertEquals(apps, order())
    }

    @Test
    fun testAScrollStartingOnAnIconDoesntOpenIt() {
        val opened = mutableListOf<WebApp>()
        show(LauncherState(apps = apps, open = { opened += it }))
        tile("Recipe Box").performTouchInput {
            down(center)
            moveBy(Offset(0f, 200f), delayMillis = 20)
            up()
        }
        assertTrue(opened.isEmpty())
    }

    @Test
    fun testRightToLeftTapOpensTheTouchedApp() {
        val opened = mutableListOf<WebApp>()
        composeRule.setContent {
            OvenlightTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) { LauncherView(LauncherState(apps = apps, open = { opened += it })) }
            }
        }
        assertTrue(tile("Recipe Box").fetchSemanticsNode().boundsInRoot.left > tile("Garden Log").fetchSemanticsNode().boundsInRoot.left)
        tile("Recipe Box").performClick()
        tile("Garden Log").performClick()
        assertEquals(listOf(recipes, garden), opened)
    }

    @Test
    fun testRefreshIcon() {
        val refreshed = mutableListOf<UUID>()
        show(LauncherState(apps = apps, refreshIcon = { refreshed += it }))
        tile("Garden Log").performTouchInput { longClick() }
        composeRule.onNodeWithText("Refresh icon").performClick()
        assertEquals(listOf(garden.id), refreshed)
    }

    @Test
    fun testAddToHomeScreen() {
        val pinned = mutableListOf<WebApp>()
        show(LauncherState(apps = apps, addToHomeScreen = { pinned += it }))
        tile("Garden Log").performTouchInput { longClick() }
        composeRule.onNodeWithText("Add to Home screen").performClick()
        assertEquals(listOf(garden), pinned)
    }

    @Test
    fun testNoEmailApp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        // No app takes the mail link, as on a phone with no email app.
        shadowOf(context).checkActivities(true)
        show(LauncherState(apps = apps, problemReport = { MailDraft(subject = "Ovenlight report: ${it.name}", body = "") }))
        tile(sharedTile).performTouchInput { longClick() }
        composeRule.onNodeWithText(ConnectionCopy.reportProblem).performClick()
        composeRule.onNodeWithText("No email app").assertIsDisplayed()
        composeRule.onNodeWithText("Write to ${AppLinks.supportEmail}.").assertIsDisplayed()
        composeRule.onNodeWithText("Copy address").performClick()
        val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
        assertEquals(AppLinks.supportEmail, clip?.getItemAt(0)?.text?.toString())
        composeRule.onNodeWithText("No email app").assertDoesNotExist()
    }

    @Test
    fun testKeyboardOpensAnApp() {
        val opened = mutableListOf<WebApp>()
        show(LauncherState(apps = apps, open = { opened += it }))
        tile("Garden Log").requestFocus().performKeyInput { pressKey(Key.Enter) }
        assertEquals(listOf(garden), opened)
    }

    /** Ctrl+Left and Ctrl+Right move a focused tile one place, as TalkBack's actions do, and no further than the ends. */
    @Test
    fun testKeyboardMovesATile() {
        val moves = mutableListOf<Pair<UUID, Int>>()
        show(LauncherState(apps = apps, move = { id, index -> moves += id to index }))
        fun press(description: String, arrow: Key) = tile(description).requestFocus().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(arrow) } }
        press(sharedTile, Key.DirectionLeft)
        assertEquals(listOf(guide.id to 0), moves)
        press(sharedTile, Key.DirectionRight)
        assertEquals(guide.id to 2, moves.last())
        press("Recipe Box", Key.DirectionLeft)
        press("Garden Log", Key.DirectionRight)
        assertEquals("past an end", 2, moves.size)
    }

    /** Android only: the contrast setting reaches the theme, and the shared-by label, as it changes, not only as Ovenlight starts. */
    @Test
    fun testHighContrastFollowsTheSettingAsItChanges() {
        lateinit var modes: UiModeManager
        var high: Boolean? = null
        composeRule.setContent {
            modes = LocalContext.current.getSystemService(UiModeManager::class.java)
            OvenlightTheme { high = LocalHighContrast.current }
        }
        assertEquals(false, high)
        shadowOf(modes).setContrast(1f)
        composeRule.waitForIdle()
        assertEquals("the theme kept the contrast it started with", true, high)
        shadowOf(modes).setContrast(0f)
        composeRule.waitForIdle()
        assertEquals("the theme kept higher contrast once it was turned down", false, high)
    }

    /** Android only: the contrast setting turns the lock screen's name flat as it changes. High contrast text has no Robolectric shadow. */
    @Test
    fun testTheNameTurnsFlatAsContrastChanges() {
        lateinit var modes: UiModeManager
        var flat: Boolean? = null
        composeRule.setContent {
            modes = LocalContext.current.getSystemService(UiModeManager::class.java)
            OvenlightTheme { flat = rememberWordmarkContrast() }
        }
        assertEquals(false, flat)
        shadowOf(modes).setContrast(1f)
        composeRule.waitForIdle()
        assertEquals("the name kept its shaded look with contrast on", true, flat)
    }
}
