package com.snowyghost.ovenlight

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Parcel
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Set up my computer, from the welcome screen and the owner's empty launcher, and Share's screen for an app that isn't shareable. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w412dp-h915dp")
// Native graphics, which vector icons and text measurement need.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SetUpComputerTests {
    @get:Rule
    val composeRule = createComposeRule()

    private val look = mutableStateOf(Look.Light)
    private val found = WebApp(name = "Chores", startURL = URI("https://chores.tail0000.ts.net/"), discovered = true)
    private val shared = WebApp(name = "Echo", startURL = URI("https://echo.taildef456.ts.net/"), discovered = true, membershipID = "m1", sharedBy = "Riley")

    @Test
    fun testSetUpStatusFollowsTheOwnerNodeAndItsApps() {
        val login = URI("https://login.tailscale.com/a/abc123")
        assertEquals(SetUpStatus.UseOwnComputers, SetUpStatus.of(ownerEnabled = false, NodeState.Idle, emptyList()))
        assertEquals(SetUpStatus.SignIn(login), SetUpStatus.of(ownerEnabled = true, NodeState.NeedsLogin(login), emptyList()))
        assertEquals(SetUpStatus.Approve, SetUpStatus.of(ownerEnabled = true, NodeState.AwaitingApproval, emptyList()))
        for (state in listOf(NodeState.NeedsLogin(null), NodeState.Idle, NodeState.Starting, NodeState.Connecting, NodeState.Retrying(2), NodeState.Failed("Can’t connect."))) {
            assertEquals("$state", SetUpStatus.Connecting, SetUpStatus.of(ownerEnabled = true, state, emptyList()))
        }
        assertEquals(SetUpStatus.Waiting, SetUpStatus.of(ownerEnabled = true, NodeState.Ready, emptyList()))
        assertEquals(SetUpStatus.Arrived(found), SetUpStatus.of(ownerEnabled = true, NodeState.Ready, listOf(found)))
        assertEquals(
            "a computer that stops answering doesn't take the arrival back",
            SetUpStatus.Arrived(found), SetUpStatus.of(ownerEnabled = true, NodeState.Retrying(1), listOf(found)),
        )
        assertEquals("a sign-in asked for again is the step to take", SetUpStatus.SignIn(login), SetUpStatus.of(ownerEnabled = true, NodeState.NeedsLogin(login), listOf(found)))
        val byHand = WebApp(name = "Notes", startURL = URI("https://notes.tail0000.ts.net/"))
        assertEquals("only an app found on the computer arrives", SetUpStatus.Waiting, SetUpStatus.of(ownerEnabled = true, NodeState.Ready, listOf(byHand)))
        assertEquals("Chores is on your phone", SetUpComputer.arrived("Chores"))
    }

    @Test
    fun testSharedAppsAloneKeepSetUpWaiting() {
        assertEquals(SetUpStatus.Waiting, SetUpStatus.of(ownerEnabled = true, NodeState.Ready, listOf(shared)))
        assertEquals(SetUpStatus.Arrived(found), SetUpStatus.of(ownerEnabled = true, NodeState.Ready, listOf(shared, found)))
    }

    /** The Signed In card, with its Set up my computer, shows until the owner has an app of their own, beside apps someone shared. */
    @Test
    fun testTheEmptyOwnerLauncherOffersSetUp() {
        fun card(owner: Boolean, apps: List<WebApp>) = OwnerEmptyState.of(owner, NodeState.Ready, hasAccount = true, lockedOut = false, apps, looked = true)
        assertEquals(OwnerEmptyState.SignedIn, card(true, emptyList()))
        assertEquals("a guest who turns owner sees it", OwnerEmptyState.SignedIn, card(true, listOf(shared)))
        assertNull(card(true, listOf(shared, found)))
        assertNull("a guest's launcher", card(false, listOf(shared)))
    }

    @Test
    fun testTheSetUpAddressIsTheStartPage() {
        assertEquals("https://ovenlight.app/start", AppLinks.setUp)
    }

    private fun node(text: String) = composeRule.onNodeWithText(text).performScrollTo()

    /** A step's row as TalkBack reads it: one element, found by its words. */
    private fun row(words: String) = composeRule.onNode(hasText(words, substring = true) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text))

    private fun stateOf(words: String) = row(words).fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)

    private fun clip(): String? = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        .primaryClip?.getItemAt(0)?.text?.toString()

    private fun layoutOf(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithText(text, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }

    /** Android: what each row shows and does as the owner's node goes from off to an app arriving. */
    @Test
    fun testTheSetUpStepsFollowTheNode() {
        val presented = mutableListOf<RootSheet>()
        val opened = mutableListOf<WebApp>()
        var enabled = 0
        var switched = 0
        var state by mutableStateOf(LauncherState())
        composeRule.setContent {
            Looked(look.value) {
                SetUpComputerScreen(
                    state.copy(present = { presented += it }, open = { opened += it }, signIn = { enabled += 1 }, useDifferentAccount = { switched += 1 }), onClose = {},
                )
            }
        }
        composeRule.inEveryLook(look) {
            node(SetUpComputer.title).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            node(SetUpComputer.intro).assertIsDisplayed()
            node("ovenlight.app/start").assertIsDisplayed()
            node(SetUpComputer.publishWait).assertIsDisplayed()
            composeRule.checkAccessibility()
        }
        composeRule.onNodeWithText("Use my own computers").assertDoesNotExist()
        node("Sign in").performClick()
        assertEquals(1, enabled)

        // The same one tap with owner mode on: NodeManager.signIn opens the page it has.
        val login = URI("https://login.tailscale.com/a/abc")
        state = LauncherState(ownerEnabled = true, ownerState = NodeState.NeedsLogin(login))
        node("Sign in").performClick()
        assertEquals(2, enabled)
        assertTrue(presented.isEmpty())

        state = state.copy(ownerState = NodeState.AwaitingApproval)
        node(SetUpComputer.approve).assertIsDisplayed()
        node("Open Machines page").performClick()
        assertEquals(RootSheet.Approve, presented.last())

        state = state.copy(ownerState = NodeState.Connecting)
        node(NodeState.Connecting.summary(lockedOut = false)).assertIsDisplayed()
        state = state.copy(ownerState = NodeState.Ready)
        node(SetUpComputer.signedIn).assertIsDisplayed()
        state = state.copy(ownerStatus = TailnetStatus.decode(status("Running", self = """"Self":{"HostName":"phone","UserID":1},""")))
        node("Signed in as riley@example.com").assertIsDisplayed()
        node("Use a different account").performClick()
        assertEquals(1, switched)

        // The arrival changes the row in place, and the row's own merged node is a polite live
        // region, so TalkBack says it whatever merges up from inside.
        state = state.copy(apps = listOf(shared, found))
        val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        row("Chores is on your phone").assert(polite)
        composeRule.onNode(polite, useUnmergedTree = true).assert(hasAnyDescendant(hasText("Chores is on your phone")))
        node("Open Chores").performClick()
        assertEquals(listOf(found), opened)
    }

    /**
     * Each step reads as one element, its number, its words and its state, and a step reads done
     * once the phone sees it done. At an arrival all three do: an app can't arrive before the
     * address was opened.
     */
    @Test
    fun testSetUpChecksTheStepsThePhoneSeesDone() {
        var state by mutableStateOf(LauncherState())
        composeRule.setContent { Looked(Look.Light) { SetUpComputerScreen(state, onClose = {}) } }
        val steps = listOf(SetUpComputer.openStep, SetUpComputer.signInStep, SetUpComputer.publishStep)
        assertEquals(listOf("Step 1", SetUpComputer.openStep), row(SetUpComputer.openStep).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text })
        assertEquals(listOf(null, null, null), steps.map(::stateOf))
        state = LauncherState(ownerEnabled = true, ownerState = NodeState.Connecting)
        assertEquals(listOf(null, null, null), steps.map(::stateOf))
        state = state.copy(ownerState = NodeState.Ready)
        assertEquals(listOf(null, SetUpComputer.done, null), steps.map(::stateOf))
        state = state.copy(apps = listOf(found))
        val done = SetUpComputer.done
        assertEquals(listOf(done, done, done), listOf(SetUpComputer.openStep, SetUpComputer.signInStep, SetUpComputer.arrived("Chores")).map(::stateOf))
    }

    /**
     * Stop using my own computers shows at the foot only before a sign-in, as Settings and the
     * Connect card's way back decide, asking first when found apps would go; a signed-in owner
     * signs out in Settings, which confirms. Reconnect shows where Settings offers it, since the
     * screen covers the launcher's pill, except beside a ready node's check and once an app arrives.
     */
    @Test
    fun testSetUpOffersStopBeforeASignInAndReconnectAsSettingsDoes() {
        var stopped = 0
        var retried = 0
        var noAccount by mutableStateOf(false)
        var state by mutableStateOf(LauncherState())
        composeRule.setContent {
            Looked(Look.Light) {
                SetUpComputerScreen(state.copy(stopOwner = { stopped += 1 }, retry = { retried += 1 }), hasNoAccount = noAccount, onClose = {})
            }
        }
        val stop = "Stop using my own computers"
        fun offers(text: String) = composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        assertFalse("owner mode off", offers(stop) || offers("Reconnect"))
        // Off with no account, on the way in, signed in and connecting, signed in and off.
        for ((case, offered) in listOf(
            (NodeState.Idle to true) to (true to true),
            (NodeState.Connecting to true) to (true to false),
            (NodeState.Retrying(1) to false) to (false to true),
            (NodeState.Idle to false) to (false to true),
        )) {
            state = LauncherState(ownerEnabled = true, ownerState = case.first)
            noAccount = case.second
            composeRule.waitForIdle()
            assertEquals("$case", offered, offers(stop) to offers("Reconnect"))
        }
        node("Reconnect").performClick()
        assertEquals(1, retried)
        state = state.copy(ownerState = NodeState.Ready)
        assertFalse("a ready node's check stands alone", offers("Reconnect"))
        state = state.copy(apps = listOf(found))
        assertFalse("an arrival leaves Open the one thing to do", offers("Reconnect"))

        state = LauncherState(ownerEnabled = true, ownerState = NodeState.NeedsLogin(URI("https://login.tailscale.com/a/abc")))
        noAccount = true
        node(stop).performClick()
        assertEquals("nothing found, so it stops at once", 1, stopped)
        // Found apps would go, so it asks first, in Settings' words.
        state = state.copy(apps = listOf(shared, found))
        node(stop).performClick()
        composeRule.onNodeWithText("Stop using your own computers?").assertIsDisplayed()
        composeRule.onNode(hasText(stop) and hasAnyAncestor(isDialog())).performClick()
        assertEquals(2, stopped)
    }

    /**
     * While Connect my computer's sign-in waits, step 2's button says it's opening, can't be
     * tapped again and has Cancel beside it; then the slow line, then Try again. Stop using my
     * own computers waits for it to end.
     */
    @Test
    fun testStepTwoFollowsTheSignIn() {
        var signIns = 0
        var cancels = 0
        var state by mutableStateOf(LauncherState(ownerEnabled = true, ownerState = NodeState.Starting, signInStage = NodeManager.SignInStage.Starting))
        composeRule.setContent {
            Looked(Look.Light) { SetUpComputerScreen(state.copy(signIn = { signIns++ }, cancelSignIn = { cancels++ }), hasNoAccount = true, onClose = {}) }
        }
        composeRule.checkAccessibility()
        node("Opening Tailscale…").assertIsDisplayed()
        composeRule.onNode(hasText("Opening Tailscale…") and hasClickAction()).assertIsNotEnabled()
        composeRule.onNodeWithText("Stop using my own computers").assertDoesNotExist()
        composeRule.onNodeWithText(NodeState.Starting.summary(lockedOut = false)).assertDoesNotExist()
        node("Cancel").performClick()
        assertEquals(1, cancels)
        state = state.copy(signInStage = NodeManager.SignInStage.Slow)
        node("This can take a moment on a slow connection.").assertIsDisplayed()
        state = state.copy(signInStage = NodeManager.SignInStage.Failed)
        node("Couldn’t reach Tailscale. Check your connection.").assertIsDisplayed()
        node("Try again").performClick()
        assertEquals(1, signIns)
        node("Cancel").assertIsDisplayed()
        state = state.copy(signInStage = NodeManager.SignInStage.None)
        node("Stop using my own computers").assertIsDisplayed()
    }

    /**
     * Android only: a sign-in control took, with no netmap yet, waits on step 2's busy button with
     * Cancel and no Try again, and past the wait's mark says Couldn't connect with Reconnect.
     */
    @Test
    fun testALandedSignInWaitsBusyThenOffersReconnect() {
        var cancels = 0
        var retried = 0
        var state by mutableStateOf(LauncherState(ownerEnabled = true, ownerState = NodeState.NeedsLogin(null), signInStage = NodeManager.SignInStage.Starting))
        composeRule.setContent {
            Looked(Look.Light) { SetUpComputerScreen(state.copy(cancelSignIn = { cancels++ }, retry = { retried++ }), hasNoAccount = true, onClose = {}) }
        }
        composeRule.onNode(hasText("Opening Tailscale…") and hasClickAction()).performScrollTo().assertIsNotEnabled()
        for (absent in listOf("Try again", "Reconnect", ConnectionCopy.couldNotConnect, "Stop using my own computers")) {
            composeRule.onNodeWithText(absent).assertDoesNotExist()
        }
        node("Cancel").performClick()
        assertEquals(1, cancels)

        state = state.copy(signInStage = NodeManager.SignInStage.None)
        node(ConnectionCopy.couldNotConnect).assertIsDisplayed()
        composeRule.onNodeWithText("Opening Tailscale…").assertDoesNotExist()
        node("Reconnect").performClick()
        assertEquals(1, retried)
    }

    /** An app that arrives while Ovenlight's lock is up isn't said: after the unlock its row is no live region. */
    @Test
    fun testTheArrivalIsntSaidWhileLocked() {
        val lock = LockManager(MemoryStore(), hasSavedData = { false }, now = { 0L })
        var state by mutableStateOf(LauncherState(ownerEnabled = true, ownerState = NodeState.Ready))
        composeRule.setContent { Looked(Look.Light) { LockGate(lock, onUnlock = {}) { SetUpComputerScreen(state, onClose = {}) } } }
        val live = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
        row(SetUpComputer.publishStep).assert(live)
        composeRule.runOnIdle { lock.lock() }
        state = state.copy(apps = listOf(found))
        composeRule.onNodeWithText(SetUpComputer.arrived("Chores"), useUnmergedTree = true).assertDoesNotExist()
        runBlocking { lock.unlock(object : Authenticator { override suspend fun authenticate() = Authenticator.Result.Success }) }
        row(SetUpComputer.arrived("Chores")).assertIsDisplayed().assert(!live)
    }

    /** At twice the text size the address shrinks to fit its line rather than breaking or running off. */
    @Test
    fun testTheAddressFitsAtTheLargestFont() {
        composeRule.setContent { Looked(Look.LargeText) { SetUpComputerScreen(LauncherState(), onClose = {}) } }
        val layout = layoutOf("ovenlight.app/start")
        assertFalse("clipped", layout.hasVisualOverflow)
        assertEquals(1, layout.lineCount)
        node(SetUpComputer.publishWait).assertIsDisplayed()
    }

    /** Copy puts the start page on the clipboard (Android's pasteboard), and the share command, each as text. */
    @Test
    fun testCopyPutsTheAddressOrTheCommandOnThePasteboard() {
        var share by mutableStateOf(false)
        composeRule.setContent {
            Looked(Look.Light) { if (share) ShareSetUpScreen("Budget", "budget", onClose = {}) else SetUpComputerScreen(LauncherState(), onClose = {}) }
        }
        node("Copy address").performClick()
        composeRule.waitForIdle()
        assertEquals(AppLinks.setUp, clip())
        share = true
        node("Copy command").performClick()
        composeRule.waitForIdle()
        assertEquals("ovenlight share budget", clip())
    }

    @Test
    fun testSendHandsTheAddressAcross() {
        var closed = 0
        composeRule.setContent { Looked(Look.Light) { SetUpComputerScreen(LauncherState(), onClose = { closed += 1 }) } }
        node("Send to my computer").performClick()
        val chooser = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        @Suppress("DEPRECATION") // getParcelableExtra(String, Class) is API 33.
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(AppLinks.setUp, send.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals("Set up Ovenlight", send.getStringExtra(Intent.EXTRA_SUBJECT))
        composeRule.onNodeWithContentDescription("Close").performClick()
        assertEquals(1, closed)
    }

    /** Below Android 13, which shows its own confirmation of a copy, Ovenlight says Copied. */
    @Test
    @Config(sdk = [30])
    fun testCopyIsConfirmedBelowAndroid13() {
        composeRule.setContent { Looked(Look.Light) { SetUpComputerScreen(LauncherState(), onClose = {}) } }
        composeRule.onNodeWithText("Copied").assertDoesNotExist()
        node("Copy address").performClick()
        composeRule.onNodeWithText("Copied").assertIsDisplayed()
    }

    /** Share for an app that isn't shareable: the one command, sent exactly. */
    @Test
    fun testShareOpensTheCommandThatStartsSharing() {
        composeRule.setContent { Looked(look.value) { ShareSetUpScreen("Budget", "budget", onClose = {}) } }
        composeRule.inEveryLook(look) {
            node("Share Budget").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            node(SetUpComputer.shareBody("Budget")).assertIsDisplayed()
            node("ovenlight share budget").assertIsDisplayed()
            node(SetUpComputer.shareFoot).assertIsDisplayed()
            composeRule.checkAccessibility()
        }
        node("Send to my computer").performClick()
        val chooser = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        @Suppress("DEPRECATION") // getParcelableExtra(String, Class) is API 33.
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals("ovenlight share budget", send.getStringExtra(Intent.EXTRA_TEXT))
        assertNull("a command has no subject", send.getStringExtra(Intent.EXTRA_SUBJECT))
    }

    /**
     * At twice the text size every line of Share's screen wraps and scrolls, the title too (it
     * heads the scrolling content rather than the fixed bar), and none runs off the screen or is
     * cut short.
     */
    @Test
    fun testTheShareScreenFitsAtTheLargestFont() {
        composeRule.setContent { Looked(Look.LargeText) { ShareSetUpScreen("Recipe Box", "recipe-box", onClose = {}) } }
        val screen = composeRule.onRoot().getUnclippedBoundsInRoot()
        for (line in listOf("Share Recipe Box", SetUpComputer.shareBody("Recipe Box"), "ovenlight share recipe-box", "Send to my computer", "Copy command", SetUpComputer.shareFoot)) {
            val bounds = composeRule.onNodeWithText(line, useUnmergedTree = true).performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$line runs off the screen", bounds.left >= screen.left && bounds.right <= screen.right)
            val layout = layoutOf(line)
            assertFalse("$line is cut short", layout.didOverflowHeight)
            assertEquals("$line is cut short", line.length, layout.getLineEnd(layout.lineCount - 1))
        }
    }

    /** Both screens come back after process death, through the parcel the system keeps; no other screen does. */
    @Test
    fun testTheScreensComeBackAfterProcessDeath() {
        fun throughProcessDeath(sheet: RootSheet?): RootSheet? {
            val state = Bundle().also { RootSheet.save(sheet, it) }
            val parcel = Parcel.obtain()
            try {
                state.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                return RootSheet.restored(Bundle.CREATOR.createFromParcel(parcel))
            } finally {
                parcel.recycle()
            }
        }
        assertEquals(RootSheet.SetUpComputer, throughProcessDeath(RootSheet.SetUpComputer))
        assertEquals(RootSheet.ShareSetUp("Budget", "budget"), throughProcessDeath(RootSheet.ShareSetUp("Budget", "budget")))
        assertNull(throughProcessDeath(RootSheet.Join(JoinRequest())))
        assertNull(throughProcessDeath(null))
        assertNull(RootSheet.restored(null))
    }
}
