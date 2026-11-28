package com.snowyghost.ovenlight

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The join screen in each state it has, in light, dark and at twice the text size, with every
 * tappable thing labeled and nothing that names the network underneath.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w412dp-h915dp")
// Native graphics, which vector icons need to draw.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class JoinViewsTests {
    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun grantOverlayHiding() {
        // The manifest's normal permission, which Robolectric doesn't grant by itself.
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
    }

    private val look = mutableStateOf(Look.Light)
    private var state by mutableStateOf(JoinState())
    private var closed = 0

    private val link = "https://ovenlight.app/join#v=1&control=https%3A%2F%2Fcontrolplane.tailscale.com&key=tskey-auth-k1&owner=Riley" +
        "&app=echo-board&invite=i1&host=echo-board.taildef456.ts.net&name=Echo+Board&to=Sam"
    private val invite = InviteLink.parse(URI(link))
    private val echo = WebApp(name = "Echo Board", startURL = URI("https://echo-board.taildef456.ts.net/"), membershipID = "m1", sharedBy = "Riley")

    /** Whether the screen is composed: the lock takes it away, and the router's request brings it back. */
    private var showing by mutableStateOf(true)

    private fun show(request: JoinRequest = JoinRequest(Result.success(invite))) {
        composeRule.setContent { Looked(look.value) { if (showing) JoinFlowScreen(request, state, onClose = { closed += 1 }) } }
    }

    private fun shownText(): List<String> {
        fun texts(node: SemanticsNode): List<String> =
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + node.children.flatMap(::texts)
        return composeRule.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().flatMap(::texts)
    }

    /** The node showing [text], scrolled to unless it's one of the actions, which stay below what scrolls. */
    private fun node(text: String) = composeRule.onNodeWithText(text).also {
        if (composeRule.onAllNodes(hasText(text) and hasAnyAncestor(hasScrollAction())).fetchSemanticsNodes().isNotEmpty()) it.performScrollTo()
    }

    /** [texts] in each look, then the label checks, and the copy rules on everything showing. */
    private fun inEveryLook(vararg texts: String) = composeRule.inEveryLook(look) {
        for (text in texts) node(text).assertIsDisplayed()
        composeRule.checkAccessibility()
        shownText().forEach(CopyRules::assertNeutral)
    }

    private fun tap(text: String) = node(text).performClick()

    @Test
    fun testTheEntryFindsAnInviteInAPastedMessageAndTheLockKeepsIt() {
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        state = JoinState(canScan = true)
        show(JoinRequest())
        inEveryLook(ConnectionCopy.invitePrompt, "Paste", "Or type it", "Invite link", "Scan invite code")
        // The two quick paths, then typing.
        val tops = listOf("Paste", "Scan invite code", "Or type it", "Invite link").map { node(it).getBoundsInRoot().top }
        assertEquals(tops.sorted(), tops)
        composeRule.onNodeWithText(ConnectionCopy.joinWithInvite).assertIsDisplayed()
        composeRule.onNodeWithText("Continue").assertIsNotEnabled()
        clipboard.setPrimaryClip(ClipData.newPlainText(null, "Pizza night? Here's Echo Board: $link"))
        tap("Paste")
        assertFalse("the invite is off the clipboard once it parsed", clipboard.hasPrimaryClip())
        inEveryLook(ConnectionCopy.joinTitle("Riley", "Echo Board"), "Join", "Not now")
        showing = false
        composeRule.waitForIdle()
        showing = true
        inEveryLook(ConnectionCopy.joinTitle("Riley", "Echo Board"))
    }

    @Test
    fun testTypedTextThatIsntAnInviteSaysSo() {
        ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java).clearPrimaryClip()
        show(JoinRequest())
        tap("Paste")
        inEveryLook("Nothing to paste. Copy the invite link, then tap Paste.")
        composeRule.onNodeWithText("Scan invite code").assertDoesNotExist()
        composeRule.onNode(hasSetTextAction()).performTextInput("https://ovenlight.app/support")
        tap("Continue")
        inEveryLook(InviteLink.ParseError.NotAnInvite.message, "Invite link")
    }

    /** A new link, typed or pasted, starts without the last one's warning. */
    @Test
    fun testTheWarningGoesWhenTheLinkChanges() {
        show(JoinRequest())
        composeRule.onNode(hasSetTextAction()).performTextInput("https://ovenlight.app/support")
        tap("Continue")
        node(InviteLink.ParseError.NotAnInvite.message).assertIsDisplayed()
        composeRule.onNode(hasSetTextAction()).performTextInput("/more")
        composeRule.onNodeWithText(InviteLink.ParseError.NotAnInvite.message).assertDoesNotExist()
    }

    /** What was pasted stays on the clipboard unless it was an invite. */
    @Test
    fun testTextThatIsntAnInviteStaysOnTheClipboard() {
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText(null, "Pizza night at 7"))
        show(JoinRequest())
        tap("Paste")
        inEveryLook(InviteLink.ParseError.NotAnInvite.message, "Invite link")
        assertEquals("Pizza night at 7", clipboard.primaryClip?.getItemAt(0)?.text.toString())
    }

    /** The pasted link is the guest's key: taking it clears it, and a copy made since stays. */
    @Test
    fun testPastingTheInviteClearsItFromThePasteboard() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText(null, "https://ovenlight.app/join#key"))
        clearClipboard(context, "https://ovenlight.app/join#key")
        assertFalse(clipboard.hasPrimaryClip())
        clipboard.setPrimaryClip(ClipData.newPlainText(null, "Dinner at 7"))
        clearClipboard(context, "https://ovenlight.app/join#key")
        assertEquals("Dinner at 7", clipboard.primaryClip?.getItemAt(0)?.text.toString())
    }

    /**
     * An invite is the guest's key, so it leaves the clipboard whichever way it came in once it
     * parsed: the Paste button, or pasted into the field. One typed or scanned never reads the
     * clipboard, where Android tells the person that Ovenlight did, so a copy of the same text stays.
     */
    @Test
    fun testEveryWayInClearsAPastedInvite() {
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        val request = JoinRequest()
        show(request)
        clipboard.setPrimaryClip(ClipData.newPlainText(null, link))
        composeRule.onNode(hasSetTextAction()).performTextInput(link)
        tap("Continue")
        composeRule.waitForIdle()
        assertFalse("pasted into the field", clipboard.hasPrimaryClip())

        // Back to the entry, now typing a few characters at a time.
        request.invite = null
        composeRule.waitForIdle()
        clipboard.setPrimaryClip(ClipData.newPlainText(null, link))
        for (part in link.chunked(4)) composeRule.onNode(hasSetTextAction()).performTextInput(part)
        tap("Continue")
        composeRule.waitForIdle()
        assertEquals("typed in, so never read", link, clipboard.primaryClip?.getItemAt(0)?.text.toString())

        // Something long pasted, then typed over: the last edit was typing, so the clipboard isn't read.
        request.invite = null
        composeRule.waitForIdle()
        val field = composeRule.onNode(hasSetTextAction())
        field.performTextInput("Pizza night at 7, bring a friend")
        field.performTextClearance()
        for (part in link.chunked(4)) field.performTextInput(part)
        tap("Continue")
        composeRule.waitForIdle()
        assertEquals("typed over what was pasted, so never read", link, clipboard.primaryClip?.getItemAt(0)?.text.toString())

        // Pasted, then the cursor moved: still the paste's invite.
        request.invite = null
        composeRule.waitForIdle()
        field.performTextClearance()
        field.performTextInput(link)
        field.performTextInputSelection(TextRange(0))
        tap("Continue")
        composeRule.waitForIdle()
        assertFalse("pasted, and the cursor moved", clipboard.hasPrimaryClip())
    }

    /** A paste over a selection of about its own length is still a paste, so its invite leaves the clipboard. */
    @Test
    fun testPastingOverASelectionOfAboutTheSameLengthClearsTheInvite() {
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        show(JoinRequest())
        val field = composeRule.onNode(hasSetTextAction())
        field.performTextInput("x".repeat(link.length - 3))
        clipboard.setPrimaryClip(ClipData.newPlainText(null, link))
        field.performTextReplacement(link)
        tap("Continue")
        composeRule.waitForIdle()
        assertFalse("pasted over the selection", clipboard.hasPrimaryClip())
    }

    @Test
    fun testALinkThatIsntUsableOffersAnother() {
        show(JoinRequest(URI("ovenlight://join?v=2&control=https%3A%2F%2Fcontrolplane.tailscale.com")))
        inEveryLook("Can’t use this invite", InviteLink.ParseError.UnsupportedVersion.message, "Try another invite")
        tap("Try another invite")
        inEveryLook(ConnectionCopy.invitePrompt)
    }

    @Test
    fun testTheQuestionNamesWhoInvitedWhom() {
        val accepted = mutableListOf<InviteLink>()
        state = JoinState(accept = { invite, _ -> accepted += invite })
        show()
        inEveryLook(ConnectionCopy.joinTitle("Riley", "Echo Board"), "Join", "Not now")
        // TalkBack also hears the address, which reads as code to a friend.
        composeRule.onNodeWithContentDescription(
            "${ConnectionCopy.joinDetail("Riley", "Echo Board", "Sam")} ${ConnectionCopy.appAddress("echo-board.taildef456.ts.net")}",
        ).assertIsDisplayed()
        composeRule.onNodeWithText(ConnectionCopy.privateServer("controlplane.tailscale.com", "Riley")).assertDoesNotExist()
        tap("Join")
        assertEquals(listOf(invite), accepted)
        tap("Not now")
        assertEquals(1, closed)
    }

    /** A trial invite asks in the trial's words: the holder's with no `to`, a friend's with one. Join, Not now and the icon stay. */
    @Test
    fun testATrialInviteAsksInTrialWords() {
        val accepted = mutableListOf<InviteLink>()
        state = JoinState(accept = { invite, _ -> accepted += invite })
        val holder = InviteLink.parse(URI(link.replace("&to=Sam", "&trial=1&v=1")))
        var request by mutableStateOf(JoinRequest(Result.success(holder)))
        composeRule.setContent { Looked(look.value) { JoinFlowScreen(request, state, onClose = { closed += 1 }) } }
        inEveryLook(TrialWords.joinTitle, TrialWords.joinDetail, "Join", "Not now")
        composeRule.onNodeWithText(ConnectionCopy.joinTitle("Riley", "Echo Board")).assertDoesNotExist()
        composeRule.onNodeWithContentDescription("${TrialWords.joinDetail} ${ConnectionCopy.appAddress("echo-board.taildef456.ts.net")}").assertIsDisplayed()
        tap("Join")
        assertEquals(listOf(holder), accepted)

        val friend = InviteLink.parse(URI("$link&trial=1&v=1"))
        request = JoinRequest(Result.success(friend))
        inEveryLook(ConnectionCopy.joinTitle("Riley", "Echo Board"), TrialWords.friendDetail("Riley", "Echo Board"), "Join", "Not now")
        composeRule.onNodeWithText(TrialWords.joinTitle).assertDoesNotExist()
        composeRule.onNodeWithText(ConnectionCopy.joinDetail("Riley", "Echo Board", "Sam")).assertDoesNotExist()
    }

    /** Below 12 the window takes taps through another app's overlay, so Join, Join on a taken name and Join again drop such a tap and say why. */
    @Test
    @Config(sdk = [30])
    fun testJoinDropsATapThroughAnOverlayOnAndroid11() {
        val accepted = mutableListOf<InviteLink>()
        val renamed = mutableListOf<String>()
        val group = invite.copy(to = "", group = true)
        state = JoinState(accept = { invite, _ -> accepted += invite }, rename = { _, name -> renamed += name }, knownName = { "Annie" })
        show(JoinRequest(Result.success(group)))
        val root = (composeRule.onNodeWithText("Join").fetchSemanticsNode().root as ViewRootForTest).view.rootView
        composeRule.tap(root, "Join", obscured = true)
        assertEquals("a tap through an overlay doesn't join", emptyList<InviteLink>(), accepted)
        composeRule.saidWhyTheTapWasDropped()
        composeRule.tap(root, "Join", obscured = false)
        assertEquals(listOf(group), accepted)

        state = state.copy(phases = mapOf(JoinKey(invite) to JoinPhase.NameTaken("Annie")))
        composeRule.waitForIdle()
        // Join waits for a name other than the taken one.
        composeRule.onNode(hasSetTextAction()).performTextReplacement("Annie B")
        composeRule.tap(root, "Join", obscured = true)
        assertEquals("nor does it rename", emptyList<String>(), renamed)
        composeRule.tap(root, "Join", obscured = false)
        assertEquals(listOf("Annie B"), renamed)

        // An app already added asks to join again.
        accepted.clear()
        state = JoinState(preflight = { Preflight.AlreadyAdded(echo) }, accept = { invite, _ -> accepted += invite })
        composeRule.waitForIdle()
        composeRule.tap(root, "Join again", obscured = true)
        assertEquals(emptyList<InviteLink>(), accepted)
        composeRule.tap(root, "Join again", obscured = false)
        assertEquals(listOf(group), accepted)
    }

    /** Any app can send the link, so while the question asks, its window drops touches through another app's overlay. */
    @Test
    fun testTheQuestionGuardsItsWindowFromOverlaysOnlyWhileItAsks() {
        show()
        val decor = (composeRule.onRoot().fetchSemanticsNode().root as ViewRootForTest).view.rootView
        fun guarded() = composeRule.runOnIdle { decor.filterTouchesWhenObscured }
        assertTrue("asking", guarded())
        state = JoinState(phases = mapOf(JoinKey(invite) to JoinPhase.Claiming))
        assertFalse("joining", guarded())
        state = JoinState()
        assertTrue("asking again", guarded())
        showing = false
        assertFalse("gone, as under the lock", guarded())
    }

    @Test
    fun testAnotherConnectionServerIsNamed() {
        show(JoinRequest(Result.success(invite.copy(control = URI("https://hs.example.com")))))
        inEveryLook(ConnectionCopy.privateServer("hs.example.com", "Riley"), "Join")
    }

    /** On a phone on its side the question and Join show without scrolling, in every look. */
    @Test
    @Config(qualifiers = "w915dp-h412dp")
    fun testOnItsSideTheQuestionAndJoinShowWithoutScrolling() {
        show()
        composeRule.inEveryLook(look) {
            composeRule.onNodeWithText(ConnectionCopy.joinTitle("Riley", "Echo Board")).assertIsDisplayed()
            composeRule.onNodeWithText("Join").assertIsDisplayed()
        }
    }

    /**
     * On a phone on its side with the keyboard up, the actions go in with what scrolls, so the
     * name field keeps the room the keyboard leaves and the focused field shows whole.
     */
    @Test
    @Config(qualifiers = "w915dp-h412dp")
    fun testOnItsSideTheKeyboardLeavesRoomForTheNameField() {
        state = JoinState(accept = { _, _ -> })
        show(JoinRequest(Result.success(invite.copy(to = "", group = true))))
        val decor = (composeRule.onRoot().fetchSemanticsNode().root as ViewRootForTest).view.rootView
        val keyboard = (composeRule.density.run { 200.dp.roundToPx() })
        composeRule.runOnUiThread {
            ViewCompat.dispatchApplyWindowInsets(
                decor,
                WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, keyboard))
                    .setVisible(WindowInsetsCompat.Type.ime(), true)
                    .build(),
            )
        }
        composeRule.waitForIdle()
        val field = composeRule.onNode(hasSetTextAction())
        field.performScrollTo()
        // The bounds in the root are cut to what shows, so the sizes tell whether the field could show whole.
        val room = composeRule.onNode(hasScrollAction() and !hasSetTextAction()).fetchSemanticsNode().size.height
        val needed = field.fetchSemanticsNode().size.height
        assertTrue("what scrolls ($room px) holds the field ($needed px)", room >= needed)
        node("Join").assertIsDisplayed()
    }

    /** And another connection server's warning shows with Join, at the largest font too, where the question scrolls to it. */
    @Test
    @Config(qualifiers = "w915dp-h412dp")
    fun testOnItsSideTheConnectionServerWarningShowsWithoutScrolling() {
        show(JoinRequest(Result.success(invite.copy(control = URI("https://hs.example.com")))))
        composeRule.inEveryLook(look) {
            composeRule.onNodeWithText(ConnectionCopy.privateServer("hs.example.com", "Riley")).assertIsDisplayed()
            composeRule.onNodeWithText("Join").assertIsDisplayed()
        }
    }

    @Test
    fun testJoiningThenOpeningTheApp() {
        val opened = mutableListOf<WebApp>()
        state = JoinState(phases = mapOf(JoinKey(invite) to JoinPhase.Claiming), open = { opened += it })
        show()
        inEveryLook(ConnectionCopy.joining("Riley", "Echo Board"), ConnectionCopy.joiningDetail)
        composeRule.onNodeWithText("Join").assertDoesNotExist()
        state = state.copy(phases = mapOf(JoinKey(invite) to JoinPhase.Joined(echo.id)), apps = listOf(echo))
        inEveryLook(ConnectionCopy.joined("Echo Board"), "It’s with your apps now, shared by Riley.", "Open Echo Board")
        // The join landing opens the app by itself. Here the screen stays, so Open opens it again.
        assertEquals(listOf(echo), opened)
        tap("Open Echo Board")
        assertEquals(listOf(echo, echo), opened)
        // Gone since, however it went (Remove app, or its access ended), the same invite asks again.
        state = state.copy(apps = emptyList())
        inEveryLook(ConnectionCopy.joinTitle("Riley", "Echo Board"), "Join")
    }

    /** The join landing while the screen shows opens the app once, for every invite (a group link's: testAGroupLinkAsksANameAndAgainWhenItsTaken). */
    @Test
    fun testJoiningOpensTheApp() {
        val opened = mutableListOf<WebApp>()
        state = JoinState(phases = mapOf(JoinKey(invite) to JoinPhase.Claiming), open = { opened += it })
        show()
        composeRule.waitForIdle()
        assertEquals(emptyList<WebApp>(), opened)
        state = state.copy(phases = mapOf(JoinKey(invite) to JoinPhase.Joined(echo.id)), apps = listOf(echo))
        composeRule.waitForIdle()
        assertEquals(listOf(echo), opened)
        // Anything else changing while it shows opens nothing more.
        state = state.copy(iconRevisions = mapOf(echo.id to 1))
        composeRule.waitForIdle()
        assertEquals(listOf(echo), opened)
    }

    /** An invite already joined when the screen appears keeps its Open button, and opens nothing by itself. */
    @Test
    fun testAnInviteAlreadyJoinedKeepsItsOpenButton() {
        val opened = mutableListOf<WebApp>()
        state = JoinState(phases = mapOf(JoinKey(invite) to JoinPhase.Joined(echo.id)), apps = listOf(echo), open = { opened += it })
        show()
        inEveryLook(ConnectionCopy.joined("Echo Board"), "Open Echo Board")
        assertEquals(emptyList<WebApp>(), opened)
        tap("Open Echo Board")
        assertEquals(listOf(echo), opened)
    }

    /**
     * A link's names are whatever its sender wrote, so once the app is here, joined now or before,
     * the screen names it as its own computer did and says who shares it. Join Again names it so
     * while the join runs too, on the screen and the launcher's banner.
     */
    @Test
    fun testTheJoinSheetNamesAnAppAlreadyAddedAsTheAppHasIt() {
        val doctored = invite.copy(name = "Bank Login", owner = "Your Bank")
        var banner by mutableStateOf(false)
        val launcher = LauncherState(
            apps = listOf(echo),
            memberships = listOf(Membership(invite, id = "m1").copy(pendingClaims = listOf(PendingClaim(doctored, java.time.Instant.now())))),
            preflight = { state.preflight(it) }, // the screen's question, as the launcher passes it
        )
        state = JoinState(preflight = { Preflight.AlreadyAdded(echo) })
        composeRule.setContent {
            Looked(look.value) {
                if (banner) {
                    PendingInvitesBanner(launcher.pendingInvites, state.phases, open = {}, held = launcher::heldApp)
                } else {
                    JoinFlowScreen(JoinRequest(Result.success(doctored)), state, onClose = {})
                }
            }
        }
        inEveryLook(ConnectionCopy.joined("Echo Board"), ConnectionCopy.joinedDetail("Riley", null), "Open Echo Board")
        assertTrue(shownText().none { "Bank" in it })

        // Join Again, while it runs.
        val joining = ConnectionCopy.joining("Riley", "Echo Board")
        state = JoinState(preflight = { Preflight.AlreadyAdded(echo) }, phases = mapOf(JoinKey(doctored) to JoinPhase.Joining))
        inEveryLook(joining)
        assertTrue("the link's names: ${shownText()}", shownText().none { "Bank" in it })
        banner = true
        inEveryLook("Echo Board", joining)
        assertTrue("the link's names: ${shownText()}", shownText().none { "Bank" in it })
        banner = false

        state = JoinState(phases = mapOf(JoinKey(doctored) to JoinPhase.Joined(echo.id)), apps = listOf(echo))
        inEveryLook(ConnectionCopy.joined("Echo Board"), ConnectionCopy.joinedDetail("Riley", null), "Open Echo Board")
        assertTrue(shownText().none { "Bank" in it })
    }

    /**
     * A link that borrows the name of an owner whose apps the phone has, from another network,
     * gets one more line on the join screen, its address included, which TalkBack reads once.
     * A second invite from the same network gets the screen as it always was.
     */
    @Test
    fun testTheJoinSheetSaysWhenALinkBorrowsAKnownOwnersName() {
        val riley = Membership(invite, id = "m1")
        state = JoinState(borrowsAName = { Claim.borrowsAName(it, listOf("Riley" to riley)) })
        val borrowed = invite.copy(owner = "riley", app = "notes", invite = "i2", host = "notes.tailevil99.ts.net", name = "Notes")
        var request by mutableStateOf(JoinRequest(Result.success(borrowed)))
        composeRule.setContent { Looked(look.value) { JoinFlowScreen(request, state, onClose = {}) } }
        val line = ConnectionCopy.otherNetwork("riley", borrowed.host)
        assertEquals("This is a different network from the riley you already have apps from. Address: notes.tailevil99.ts.net", line)
        inEveryLook(ConnectionCopy.joinTitle("riley", "Notes"), line)
        assertEquals("the line, once, as its own element", 1, shownText().count { it == line })
        assertTrue("the address read only in the line: ${shownText()}", shownText().none { it != line && borrowed.host in it })

        val second = invite.copy(app = "notes", invite = "i3", host = "notes.taildef456.ts.net", name = "Notes")
        request = JoinRequest(Result.success(second))
        inEveryLook(ConnectionCopy.joinTitle("Riley", "Notes"))
        assertTrue("a second invite from the same network: ${shownText()}", shownText().none { "different network" in it })
        val words = ConnectionCopy.joinDetail("Riley", "Notes", "Sam")
        assertTrue("the address stays on the invite's words", shownText().contains("$words ${ConnectionCopy.appAddress(second.host)}"))
    }

    /** A label that wraps, at twice the text size, grows its button rather than losing its second line. */
    @Test
    fun testALongButtonLabelGrowsItsButton() {
        val name = "Echo Board for the Whole Neighborhood"
        state = JoinState(preflight = { Preflight.AlreadyAdded(echo.copy(name = name)) })
        look.value = Look.LargeText
        show(JoinRequest(Result.success(invite.copy(name = name))))
        val button = composeRule.onNode(hasClickAction() and hasText("Open $name")).getBoundsInRoot()
        assertTrue("${button.height}", button.height > 56.dp)
    }

    @Test
    fun testAnAppAlreadyHereCanBeJoinedAgain() {
        val accepted = mutableListOf<InviteLink>()
        val opened = mutableListOf<WebApp>()
        state = JoinState(preflight = { Preflight.AlreadyAdded(echo) }, accept = { invite, _ -> accepted += invite }, open = { opened += it })
        show()
        inEveryLook(ConnectionCopy.joined("Echo Board"), "Open Echo Board", "Join again")
        tap("Join again")
        tap("Open Echo Board")
        assertEquals(listOf(invite), accepted)
        assertEquals(listOf(echo), opened)
    }

    @Test
    fun testANetworkFailureOffersTryAgainOrStop() {
        val retried = mutableListOf<InviteLink>()
        val canceled = mutableListOf<InviteLink>()
        state = JoinState(
            phases = mapOf(JoinKey(invite) to JoinPhase.Failed(JoinError.Network)), retry = { retried += it },
            cancel = { invite, done ->
                canceled += invite
                done()
            },
        )
        show()
        inEveryLook(JoinError.Network.title("Riley", "Echo Board"), JoinError.Network.message("Riley", "Echo Board"), "Try again", "Stop joining")
        tap("Try again")
        assertEquals(listOf(invite), retried)
        tap("Stop joining")
        assertEquals(listOf(invite), canceled)
        assertEquals("closed once the invite is withdrawn", 1, closed)
    }

    /**
     * Once the invite's key registered this phone, Stop joining asks first, since withdrawing may
     * spend the invite: Keep waiting keeps it, and Stop joining in the question withdraws.
     */
    @Test
    fun testStopJoiningAsksFirstOnceTheInviteRegisteredThisPhone() {
        val canceled = mutableListOf<InviteLink>()
        state = JoinState(
            phases = mapOf(JoinKey(invite) to JoinPhase.Failed(JoinError.Network)), registered = { true },
            cancel = { invite, done ->
                canceled += invite
                done()
            },
        )
        show()
        tap("Stop joining")
        inEveryLook(ConnectionCopy.stopJoiningTitle("Echo Board"), ConnectionCopy.stopJoiningDetail("Riley"), "Keep waiting")
        tap("Keep waiting")
        composeRule.onNodeWithText(ConnectionCopy.stopJoiningTitle("Echo Board")).assertDoesNotExist()
        assertEquals(emptyList<InviteLink>(), canceled)
        tap("Stop joining")
        composeRule.onNode(hasText("Stop joining") and hasAnyAncestor(isDialog())).performClick()
        assertEquals(listOf(invite), canceled)
        assertEquals("closed once the invite is withdrawn", 1, closed)
    }

    /** A key the control server refused may have been used, canceled or expired; one the connector didn't take was canceled. */
    @Test
    fun testARefusedKeyMayHaveBeenUsedWhereANotInvitedOneWasCanceled() {
        state = JoinState(phases = mapOf(JoinKey(invite) to JoinPhase.Failed(JoinError.KeyRefused)))
        show()
        inEveryLook(JoinError.KeyRefused.title("Riley", "Echo Board"), "It may have been used already, canceled or expired. Ask Riley for a new one.")
        state = state.copy(phases = mapOf(JoinKey(invite) to JoinPhase.Failed(JoinError.NotInvited)))
        inEveryLook(JoinError.NotInvited.title("Riley", "Echo Board"), "Riley may have canceled it. Ask Riley for a new one.")
    }

    /**
     * Android only: a group link asks a name, starting with the one this phone has with its
     * owner, Join waits for one, and a taken name asks again on the same screen. Once joined, it
     * says who the phone joined as.
     */
    @Test
    fun testAGroupLinkAsksANameAndAgainWhenItsTaken() {
        val group = invite.copy(to = "", group = true)
        val accepted = mutableListOf<Pair<InviteLink, String?>>()
        val renamed = mutableListOf<String>()
        val opened = mutableListOf<WebApp>()
        var known: String? = null
        state = JoinState(
            accept = { invite, name -> accepted += invite to name }, rename = { _, name -> renamed += name }, knownName = { known }, open = { opened += it },
        )
        show(JoinRequest(Result.success(group)))
        inEveryLook(ConnectionCopy.groupJoinDetail("Riley", "Echo Board"), ConnectionCopy.yourName, "Join")
        node("Join").assertIsNotEnabled()
        composeRule.onNode(hasSetTextAction()).performTextInput("  Annie ")
        tap("Join")
        assertEquals(listOf(group to "Annie"), accepted)

        state = state.copy(phases = mapOf(JoinKey(invite) to JoinPhase.NameTaken("Annie")))
        inEveryLook(ConnectionCopy.nameTakenTitle, ConnectionCopy.nameTaken("Annie"), "Join", "Stop joining")
        // The field still holds the taken name: it says so, and Join waits for another.
        composeRule.onNodeWithText(ConnectionCopy.nameTakenField("Annie")).assertIsDisplayed()
        node("Join").assertIsNotEnabled()
        composeRule.onNode(hasSetTextAction()).performTextReplacement("annie")
        node("Join").assertIsNotEnabled()
        composeRule.onNode(hasSetTextAction()).performTextReplacement("Annie B")
        composeRule.onNodeWithText(ConnectionCopy.nameTakenField("Annie")).assertDoesNotExist()
        tap("Join")
        assertEquals(listOf("Annie B"), renamed)

        known = "Annie B"
        state = state.copy(phases = mapOf(JoinKey(invite) to JoinPhase.Joined(echo.id)), apps = listOf(echo))
        inEveryLook(ConnectionCopy.joinedDetail("Riley", "Annie B"))
        composeRule.onNode(hasSetTextAction()).assertDoesNotExist()
        // Joined after its name step, it opens the app once, as every invite does.
        assertEquals(listOf(echo), opened)
    }

    /** As on the iPhone: why a typed name waits is said to TalkBack as it shows, as the errors beside it are. */
    @Test
    fun testANameProblemIsSaidAsItShows() {
        state = JoinState(knownName = { "Sam" })
        show(JoinRequest(Result.success(invite.copy(to = "", group = true))))
        composeRule.onNodeWithText(ConnectionCopy.nameDash).assertDoesNotExist()
        composeRule.onNode(hasSetTextAction()).performTextReplacement(" -Sam")
        val said = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite) and hasAnyDescendant(hasText(ConnectionCopy.nameDash))
        composeRule.onNode(said, useUnmergedTree = true).assertExists()
    }

    /**
     * As on the iPhone: the invite scanner's Cancel, its only way out, takes a tap 48 dp tall,
     * not only one on its word. Its touch bounds are the frame TalkBack gives it too.
     */
    @Test
    fun testTheScannersCancelTakesAWholeTap() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.CAMERA)
        state = JoinState(canScan = true)
        show(JoinRequest())
        tap("Scan invite code")
        val cancel = composeRule.onNode(hasText("Cancel") and hasClickAction()).fetchSemanticsNode().touchBoundsInRoot
        val tall = with(composeRule.density) { cancel.height.toDp() }
        assertTrue("Cancel takes a tap $tall tall", tall >= 48.dp)
    }

    /** Android only: the name field starts with the one this phone has with the owner. */
    @Test
    fun testAGroupLinksNameStartsWithTheOneThisPhoneHas() {
        val accepted = mutableListOf<String?>()
        state = JoinState(accept = { _, name -> accepted += name }, knownName = { "Sam" })
        show(JoinRequest(Result.success(invite.copy(to = "", group = true))))
        tap("Join")
        assertEquals(listOf<String?>("Sam"), accepted)
    }

    @Test
    fun testAFinalFailureAndAnOwnAppAreDone() {
        state = JoinState(phases = mapOf(JoinKey(invite) to JoinPhase.Failed(JoinError.UsedOnAnotherDevice)))
        show()
        inEveryLook(JoinError.UsedOnAnotherDevice.title("Riley", "Echo Board"), "Done")
        composeRule.onNodeWithText("Try again").assertDoesNotExist()
        state = JoinState(preflight = { Preflight.Refused(JoinError.OwnApp) })
        inEveryLook(JoinError.OwnApp.title("Riley", "Echo Board"), JoinError.OwnApp.message("Riley", "Echo Board"), "Done")
        tap("Done")
        assertEquals(1, closed)
    }
}
