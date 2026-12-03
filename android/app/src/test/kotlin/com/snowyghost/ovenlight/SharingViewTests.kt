package com.snowyghost.ovenlight

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.os.Looper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasParent
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.size
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.io.ByteArrayOutputStream
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * People & sharing, the invite composer and the feedback inbox from hand-made connector answers,
 * with every tappable thing labeled (see checkAccessibility); contrast and touch targets on a
 * device, in ScreenAccessibilityTests.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w411dp-h891dp")
// Real drawing, which the icons and images need.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharingViewTests {
    @get:Rule
    val composeRule = createComposeRule()

    // The pages count days from the real clock on the phone's calendar: one with no clock change, so 86,400 s is always a day.
    private val phonesZone = TimeZone.getDefault()

    @Before
    fun pinTheZone() = TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

    @After
    fun restoreTheZone() = TimeZone.setDefault(phonesZone)

    private val now = Instant.now()
    private fun ago(days: Long): Instant = now.minusSeconds(86_400 * days)

    private val club = AdminApp("book-club", "Book Club", "https://book-club.tail1.ts.net/", online = true, shareable = true, guests = 2)
    private val budget = AdminApp("budget", "Budget", "https://budget.tail1.ts.net/", online = false, shareable = false)
    private val machine = OwnerSharing.Machine(
        adminHost = "book-club.tail1.ts.net",
        apps = listOf(club, budget),
        guests = AdminGuestList(
            guests = listOf(
                AdminGuest("n1", "p1", "Sam", "book-club", claimedAt = ago(120), lastOpened = ago(64)),
                AdminGuest("n4", "p1", "Sam", "book-club", claimedAt = ago(63), lastOpened = now),
                AdminGuest("n2", "p2", "Kim", "book-club", claimedAt = ago(30), lastOpened = ago(1)),
            ),
            invites = listOf(
                AdminInvite("i3", "Lee", "p3", "book-club", AdminInvite.sent, expires = now.plusSeconds(86_400)),
                AdminInvite("i4", "App Review", "p4", "book-club", AdminInvite.sent, expires = now.plusSeconds(86_400 * 80), review = true),
            ),
            openedSince = ago(200),
            taggedDevices = AdminTaggedDevices(apps = 1, guests = 3, tailnet = 5),
        ),
        feedback = listOf(AdminFeedback("f1", now.minusSeconds(1_800), "book-club", "Sam", "guest", note = "The chapter list stops scrolling.", screenshot = "f1.png")),
    )

    /** Each request the screens send, and what the connector answers. */
    private val requests = mutableListOf<Request>()
    private var answer: (Request) -> FetchResponse? = { FetchResponse(200, """{"removed":[]}""".toByteArray()) }
    private val confirmed = mutableListOf<String>()
    private var refreshes = 0

    private fun state(machines: List<OwnerSharing.Machine> = listOf(machine), confirm: Boolean = true, flow: MutableStateFlow<List<OwnerSharing.Machine>> = MutableStateFlow(machines)) = SharingState(
        flow,
        client = { AdminClient(it.adminHost) { request -> requests += request; answer(request) } },
        confirm = { reason -> confirmed += reason; confirm },
        refresh = { refreshes += 1 },
    )

    /**
     * Not connected offers the step past it by the owner's node, as the launcher's cards do: the
     * sign-in page in one tap, the Machines page for an approval, Try again for a node that's off or
     * failed, Connecting with progress alone while it's on its way, and for a stuck one what to do
     * with no button.
     */
    @Test
    fun testNotConnectedOffersTheStepPastIt() {
        val page = URI("https://login.tailscale.com/a/1")
        val taken = mutableListOf<NotConnectedStep>()
        var step: NotConnectedStep? by mutableStateOf(NotConnectedStep.SignIn(page))
        composeRule.setContent {
            OvenlightTheme { SharingScreen(state().copy(isAvailable = false, notConnected = step, takeStep = { taken += it }), SharingPlace(SharingPage.List), onClose = {}, scope = rememberCoroutineScope()) }
        }
        for ((shown, button) in listOf(NotConnectedStep.SignIn(page) to "Sign in", NotConnectedStep.Approve to "Open Machines page", NotConnectedStep.TryAgain to "Try again")) {
            step = shown
            composeRule.onNodeWithText(button).performClick()
            assertEquals(shown, taken.removeAt(taken.lastIndex))
            composeRule.onNodeWithText("Ovenlight needs to be connected to your computers to manage sharing.").assertExists()
        }
        for (shown in listOf(NotConnectedStep.Busy, NotConnectedStep.Stuck, null)) {
            step = shown
            composeRule.onNode(hasClickAction() and (hasText("Sign in") or hasText("Open Machines page") or hasText("Try again"))).assertDoesNotExist()
            composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).let { if (shown == NotConnectedStep.Busy) it.assertExists() else it.assertDoesNotExist() }
            composeRule.onNodeWithText(ConnectionCopy.stuckBody).let { if (shown == NotConnectedStep.Stuck) it.assertExists() else it.assertDoesNotExist() }
            val busy = shown == NotConnectedStep.Busy
            composeRule.onNodeWithText(ConnectionCopy.connecting).let { if (busy) it.assertExists() else it.assertDoesNotExist() }
            composeRule.onNodeWithText("Not connected").let { if (busy) it.assertDoesNotExist() else it.assertExists() }
            composeRule.onNodeWithText("Ovenlight needs to be connected to your computers to manage sharing.").let { if (shown == null) it.assertExists() else it.assertDoesNotExist() }
        }
        assertEquals(emptyList<NotConnectedStep>(), taken)
    }

    /**
     * The step by the owner's node: none while owner mode is off or the node is ready. A landed
     * sign-in ([NodeState.landed]) is busy while its wait runs and Try again past it.
     */
    @Test
    fun testTheNotConnectedCardsStep() {
        val page = URI("https://login.tailscale.com/a/1")
        assertEquals(NotConnectedStep.Busy, NotConnectedStep.of(ownerEnabled = true, NodeState.NeedsLogin(null), signInPending = true))
        assertEquals(NotConnectedStep.SignIn(page), NotConnectedStep.of(ownerEnabled = true, NodeState.NeedsLogin(page), signInPending = true))
        val cases = listOf(
            NodeState.NeedsLogin(page) to NotConnectedStep.SignIn(page), NodeState.NeedsLogin(null) to NotConnectedStep.TryAgain,
            NodeState.AwaitingApproval to NotConnectedStep.Approve, NodeState.Idle to NotConnectedStep.TryAgain,
            NodeState.Failed(ConnectionCopy.couldNotStart) to NotConnectedStep.TryAgain, NodeState.Failed(ConnectionCopy.stuck) to NotConnectedStep.Stuck,
            NodeState.Starting to NotConnectedStep.Busy, NodeState.Connecting to NotConnectedStep.Busy, NodeState.Retrying(1) to NotConnectedStep.Busy,
            NodeState.Ready to null,
        )
        for ((state, step) in cases) {
            assertEquals("$state", step, NotConnectedStep.of(ownerEnabled = true, state))
            assertNull("$state, owner mode off", NotConnectedStep.of(ownerEnabled = false, state))
        }
    }

    /** The list's rows start their text in one column, an app's icon or not. */
    @Test
    fun testTheListsRowsLineUp() {
        show(state())
        val starts = listOf("Book Club", "People", "Feedback").map { composeRule.onNodeWithText(it, useUnmergedTree = true).getUnclippedBoundsInRoot().left }
        assertEquals(starts.toString(), 1, starts.toSet().size)
    }

    private fun show(state: SharingState, root: SharingPage = SharingPage.List) = show(state, SharingPlace(root))

    private fun show(state: SharingState, place: SharingPlace) {
        composeRule.setContent { OvenlightTheme { SharingScreen(state, place, onClose = {}, scope = rememberCoroutineScope()) } }
        composeRule.checkAccessibility()
    }

    private fun text(text: String) = composeRule.onNodeWithText(text).performScrollTo()

    private fun focusEveryWindow() {
        val global = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        val names = global.javaClass.getMethod("getViewRootNames").invoke(global) as Array<*>
        names.map { global.javaClass.getMethod("getRootView", String::class.java).invoke(global, it) as android.view.View }.forEach { decor ->
            val root = android.view.View::class.java.getMethod("getViewRootImpl").invoke(decor)
            root.javaClass.getDeclaredMethod("windowFocusChanged", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(root, true)
        }
    }

    private fun inDialog(text: String) = composeRule.onNode(hasText(text) and hasAnyAncestor(isDialog()))

    /** [text] in a dialog, in a polite live region: TalkBack announces it as it appears. */
    private fun announcedInDialog(text: String) = composeRule.onNode(
        hasText(text) and hasAnyAncestor(isDialog()) and hasParent(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)),
        useUnmergedTree = true,
    )

    private fun Request.line() = "$method ${url.encodedPath}${url.encodedQuery?.let { "?$it" }.orEmpty()}"

    /** The words are English only, so counts follow English's rules whatever the phone's language: 21 isn't "one". */
    @Test
    @Config(qualifiers = "ru-w411dp-h891dp")
    fun testCountsFollowEnglishOnAPhoneInAnotherLanguage() {
        show(state(listOf(machine.copy(apps = listOf(club.copy(guests = 21), budget)))))
        text("Online · 21 people").assertIsDisplayed()
    }

    /** A refresh that reorders the people keeps an open menu with the person it was opened for. */
    @Test
    fun testAnOpenRowMenuStaysWithItsPerson() {
        val machines = MutableStateFlow(listOf(machine))
        show(state(flow = machines), SharingPage.People)
        composeRule.onNodeWithContentDescription("Kim options").performClick()
        val lee = AdminGuest("n9", "p9", "Lee", "book-club", claimedAt = ago(2), lastOpened = now.plusSeconds(60))
        machines.value = listOf(machine.copy(guests = machine.guests.copy(guests = machine.guests.guests + lee)))
        composeRule.onNodeWithText("Remove Kim").assertIsDisplayed()
    }

    /** TalkBack announces what a long press on a person does. */
    @Test
    fun testALongPressOnAPersonIsLabeledSelect() {
        show(state(), SharingPage.People)
        val row = composeRule.onAllNodes(hasText("Kim") and hasClickAction()).fetchSemanticsNodes().first()
        assertEquals("Select", row.config[androidx.compose.ui.semantics.SemanticsActions.OnLongClick].label)
    }

    /** Android only: People's menu offers Refresh, for keyboards and Switch Access, which can't pull. */
    @Test
    fun testPeoplesMenuRefreshes() {
        show(state(), SharingPage.People)
        composeRule.onNodeWithContentDescription("More").performClick()
        composeRule.onNodeWithText("Refresh").performClick()
        composeRule.waitForIdle()
        assertEquals(1, refreshes)
    }

    @Test
    fun testPeopleAndSharingListsEachComputersApps() {
        show(state())
        text("Book Club").assertIsDisplayed()
        text("Online · 2 people").assertIsDisplayed()
        text("Can’t be reached · Only you").assertIsDisplayed()
        text("People").assertIsDisplayed()
        text(SharingList.taggedDevices(listOf(machine))!! + " Learn more").assertIsDisplayed()
        composeRule.onNodeWithText("Feedback").performClick()
        text("The chapter list stops scrolling.").assertIsDisplayed()
        text("Sam · Book Club · 30 minutes ago").assertIsDisplayed()
    }

    /** A group joiner can type any name: one that reads as "You" is marked as a guest's, so it never reads as the owner's own feedback. */
    @Test
    fun testAGuestNamedYouDoesntReadAsTheOwner() {
        val feedback = listOf(
            AdminFeedback("f1", now.minusSeconds(1_800), "book-club", "you", "guest", note = "The chapter list stops scrolling."),
            AdminFeedback("f2", now.minusSeconds(7_200), "book-club", "Dimitri", "owner", note = "The cover is blurry."),
            // As the connector reads names: a hidden character doesn't tell it apart.
            AdminFeedback("f3", now.minusSeconds(10_800), "book-club", "You\u200B", "guest", note = "The search misses authors."),
            AdminFeedback("f4", now.minusSeconds(14_400), "book-club", "Y\uFE0Fou\n", "guest", note = "The list forgets my place."),
        )
        show(state(listOf(machine.copy(feedback = feedback))))
        composeRule.onNodeWithText("Feedback").performClick()
        text("you (guest) · Book Club · 30 minutes ago").assertIsDisplayed()
        text("You\u200B (guest) · Book Club · 3 hours ago").assertIsDisplayed()
        text("Y\uFE0Fou\n (guest) · Book Club · 4 hours ago").assertIsDisplayed()
        text("You · Book Club · 2 hours ago").assertIsDisplayed()
    }

    /** Not connected, the last answer's apps keep their names and who they're for, but not whether they're online, which no one knows now. */
    @Test
    fun testARowSaysOnlineOnlyWhileConnected() {
        show(state().copy(isAvailable = false))
        text("Not connected").assertIsDisplayed()
        text("Book Club").assertIsDisplayed()
        text("2 people").assertIsDisplayed()
        text("Only you").assertIsDisplayed()
        composeRule.onNodeWithText("Online", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Can’t be reached", substring = true).assertDoesNotExist()
        text("People").assertIsDisplayed()
    }

    @Test
    fun testPeopleAndSharingSaysWhyItsEmpty() {
        show(state(emptyList()).copy(isAvailable = false))
        text("Not connected").assertIsDisplayed()
        text("Ovenlight needs to be connected to your computers to manage sharing.").assertIsDisplayed()
    }

    @Test
    fun testNoComputerAnsweringSaysWhatWentWrong() {
        show(state(emptyList()).copy(problem = AdminError.NotOwner.message))
        text("No computers answered").assertIsDisplayed()
        text(AdminError.NotOwner.message).assertIsDisplayed()
    }

    /** Android only: an app or person page with nothing to show, after a refresh that failed, says why. */
    @Test
    fun testAPageWhoseComputerDidntAnswerSaysWhy() {
        show(state(emptyList()).copy(problem = AdminError.Unreachable.message), SharingPage.App(machine.id, "book-club"))
        text("No computers answered").assertIsDisplayed()
        text(AdminError.Unreachable.message).assertIsDisplayed()
        composeRule.onNodeWithText("App not found").assertDoesNotExist()
    }

    /** App Review's invite cancels only once asked, as People keeps it out of selection; others cancel at once. */
    @Test
    fun testCancelingTheReviewInviteAsksFirst() {
        answer = { FetchResponse(200, """{"id":"i4","to":"App Review","person":"p4","app":"book-club","state":"canceled","expires":"${now.plusSeconds(60)}"}""".toByteArray()) }
        show(state(), SharingPage.App(machine.id, "book-club"))
        composeRule.onNodeWithContentDescription("For App Review options").performScrollTo().performClick()
        composeRule.onNodeWithText("Cancel invite").performClick()
        inDialog("Cancel the review invite?").assertIsDisplayed()
        inDialog("A review under way needs this invite. Once it’s canceled, the reviewer can’t join.").assertIsDisplayed()
        inDialog("Keep").performClick()
        composeRule.waitForIdle()
        assertEquals(emptyList<String>(), requests.map { it.line() })
        composeRule.onNodeWithContentDescription("For App Review options").performClick()
        composeRule.onNodeWithText("Cancel invite").performClick()
        inDialog("Cancel invite").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("DELETE /v1/invites/i4"), requests.map { it.line() })

        requests.clear()
        composeRule.onNodeWithContentDescription("For Lee options").performClick()
        composeRule.onNodeWithText("Cancel invite").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("DELETE /v1/invites/i3"), requests.map { it.line() })
    }

    /**
     * Every removal confirmation says a phone keeps its copy when an app the removal takes
     * keeps copies for everyone, and promises no access on any device only when none does.
     */
    @Test
    fun testRemovalsSayWhenPhonesKeepCopies() {
        val coach = AdminApp("coach", "Coach", "https://coach.t.ts.net/", online = true, shareable = true, guests = 1, keepWarm = "everyone")
        val notes = AdminApp("notes", "Notes", "https://notes.t.ts.net/", online = true, shareable = true, guests = 1)
        val onCoach = AdminGuest("nPhone", "p1", "Sam", "coach", claimedAt = ago(1))
        val onNotes = AdminGuest("nPhone", "p1", "Sam", "notes", claimedAt = ago(1))
        assertTrue(SharingCopy.keepsCopies(listOf(onCoach, onNotes), listOf(coach, notes)))
        assertFalse(SharingCopy.keepsCopies(listOf(onNotes), listOf(coach, notes)))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val kept = "Each of their phones keeps its saved copy until Ovenlight next connects on it, 30 days at most."
        val devices = "Each of their devices is also removed from your Tailscale network unless it has another of your apps."
        assertEquals("Sam can’t open Coach anymore. $kept $devices", context.getString(SharingCopy.removalFromApp(copies = true), "Sam", "Coach"))
        assertEquals("Sam can’t open Notes anymore, on any device. $devices", context.getString(SharingCopy.removalFromApp(copies = false), "Sam", "Notes"))
        assertEquals(
            "Sam can’t open your apps anymore, and their devices are removed from your Tailscale network. $kept",
            context.getString(SharingCopy.removal(copies = true), "Sam"),
        )
        assertEquals(
            "Sam can’t open your apps anymore, on any device, and their devices are removed from your Tailscale network.",
            context.getString(SharingCopy.removal(copies = false), "Sam"),
        )
        assertEquals(
            "Sam can’t open your apps on this device anymore, and it’s removed from your Tailscale network. It keeps its saved copy until Ovenlight next connects on it, 30 days at most.",
            context.getString(SharingCopy.removalOfDevice(copies = true), "Sam"),
        )
    }

    @Test
    fun testAnAppsPeopleAndTheirRemoval() {
        show(state(), SharingPage.App(machine.id, "book-club"))
        text("Share Book Club…").assertIsDisplayed()
        text("2 devices · opened today").assertIsDisplayed()
        text("1 device · opened yesterday").assertIsDisplayed()
        text("Unused, expires tomorrow").assertIsDisplayed()
        text("Review invite, expires ${machine.guests.invites[1].expiresIn()}").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Sam options").performClick()
        composeRule.onNodeWithText("Add a device for Sam").assertIsDisplayed()
        // As Sam's own page words it: "Remove Sam" is removal from every app.
        composeRule.onNodeWithText("Remove Sam from Book Club").performClick()
        inDialog("Remove Sam from Book Club?").assertIsDisplayed()
        inDialog("Sam can’t open Book Club anymore, on any device. Each of their devices is also removed from your Tailscale network unless it has another of your apps.")
            .assertIsDisplayed()
        inDialog("Remove").performClick()
        composeRule.waitForIdle()
        assertEquals("the screen lock first, for this", listOf("Remove Sam from Book Club"), confirmed)
        assertEquals(listOf("DELETE /v1/guests/p1?app=book-club&by=person"), requests.map { it.line() })
        assertEquals("1", requests.single().header(AdminAPI.header))
        assertEquals(1, refreshes)
    }

    /** An app that leaves the list while its removal asks is "the app", as on the iPhone: its slug is no name people know. */
    @Test
    fun testARemovalFromAnAppThatWentSaysTheApp() {
        val flow = MutableStateFlow(listOf(machine))
        show(state(flow = flow), SharingPage.App(machine.id, "book-club"))
        composeRule.onNodeWithContentDescription("Sam options").performClick()
        composeRule.onNodeWithText("Remove Sam from Book Club").performClick()
        flow.value = listOf(machine.copy(apps = machine.apps.filter { it.slug != "book-club" }))
        composeRule.waitForIdle()
        inDialog("Remove Sam from the app?").assertIsDisplayed()
        inDialog("Sam can’t open the app anymore, on any device. Each of their devices is also removed from your Tailscale network unless it has another of your apps.")
            .assertIsDisplayed()
    }

    @Test
    fun testNothingIsRemovedWithoutTheScreenLock() {
        show(state(confirm = false), SharingPage.App(machine.id, "book-club"))
        composeRule.onNodeWithContentDescription("Kim options").performClick()
        composeRule.onNodeWithText("Remove Kim from Book Club").performClick()
        inDialog("Remove").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("Remove Kim from Book Club"), confirmed)
        assertEquals(emptyList<Request>(), requests)
    }

    @Test
    fun testCancelingAnInviteSaysWhenItFails() {
        answer = { FetchResponse(404, """{"error":"that invite was already used","code":"not_found"}""".toByteArray()) }
        show(state(), SharingPage.App(machine.id, "book-club"))
        composeRule.onNodeWithContentDescription("For Lee options").performScrollTo().performClick()
        composeRule.onNodeWithText("Cancel invite").performClick()
        composeRule.waitForIdle()
        assertEquals("no screen lock for an invite no one used", emptyList<String>(), confirmed)
        assertEquals(listOf("DELETE /v1/invites/i3"), requests.map { it.line() })
        text("That invite was already used").assertIsDisplayed()
    }

    /** A cancel or a removal under way on an app's page says so, and the rows' menus wait for it. */
    @Test
    fun testAnAppsChangeUnderWaySaysSo() {
        val gate = CompletableDeferred<Unit>()
        val sharing = SharingState(MutableStateFlow(listOf(machine)), client = {
            AdminClient(it.adminHost) { request -> requests += request; gate.await(); FetchResponse(200, """{"removed":[]}""".toByteArray()) }
        })
        show(sharing, SharingPage.App(machine.id, "book-club"))
        composeRule.onNodeWithContentDescription("For Lee options").performScrollTo().performClick()
        composeRule.onNodeWithText("Cancel invite").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("DELETE /v1/invites/i3"), requests.map { it.line() })
        composeRule.onNodeWithContentDescription("Canceling").assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        composeRule.onNodeWithContentDescription("Sam options").assertDoesNotExist()
        gate.complete(Unit)
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Canceling").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Sam options").assertExists()
    }

    /** A refresh, from TalkBack's Refresh as from a pull, puts away a failed change's error: what it lists is current. */
    @Test
    fun testARefreshPutsAwayAFailedChangesError() {
        answer = { FetchResponse(404, """{"error":"that invite was already used","code":"not_found"}""".toByteArray()) }
        show(state(), SharingPage.App(machine.id, "book-club"))
        composeRule.onNodeWithContentDescription("For Lee options").performScrollTo().performClick()
        composeRule.onNodeWithText("Cancel invite").performClick()
        composeRule.waitForIdle()
        text("That invite was already used").assertIsDisplayed()
        val refresh = SemanticsMatcher("offers Refresh") { node -> node.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsActions.CustomActions) { null }?.any { it.label == "Refresh" } == true }
        val title = composeRule.onNode(hasText("Book Club") and refresh).fetchSemanticsNode()
        composeRule.runOnIdle { title.config[androidx.compose.ui.semantics.SemanticsActions.CustomActions].first { it.label == "Refresh" }.action() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("That invite was already used").assertDoesNotExist()
    }

    /** A page whose feedback or person went names itself all the same and says so, never blank. */
    @Test
    fun testAPageWhoseItemWentSaysSo() {
        show(state(), SharingPage.FeedbackItem(machine.id, "gone"))
        composeRule.onNodeWithText("Feedback").assertIsDisplayed()
        text("Feedback not found").assertIsDisplayed()
    }

    @Test
    fun testAPageWhosePersonWentSaysSo() {
        show(state(), SharingPage.Person(machine.id, "gone"))
        composeRule.onNodeWithText("Person").assertIsDisplayed()
        text("Not shared anymore").assertIsDisplayed()
    }

    @Test
    fun testAnAppThatIsntShareableSaysHowToShareIt() {
        show(state(), SharingPage.App(machine.id, "budget"))
        text("Budget is only for you.").assertIsDisplayed()
        text("To share it, run this on its computer: ovenlight share budget").assertIsDisplayed()
        // Which the footer finds in it, to set in code type.
        assertTrue(ApplicationProvider.getApplicationContext<Context>().getString(R.string.sharing_not_shareable_footer, "budget").contains(SharingList.shareCommand("budget")))
        composeRule.onNodeWithText("People").assertDoesNotExist()
    }

    /** The share footer tells both kinds of invite apart once the connector offers group links. */
    @Test
    fun testTheShareFooterNamesGroupLinks() {
        val personal = "Each invite is a link that works once, on one phone, for 7 days. Guests reach only this app."
        val machines = MutableStateFlow(listOf(machine))
        show(state(flow = machines), SharingPage.App(machine.id, "book-club"))
        text(personal).assertIsDisplayed()
        machines.value = listOf(machine.copy(guests = machine.guests.copy(can = setOf("group"))))
        composeRule.waitForIdle()
        text("A personal invite works once, on one phone, for 7 days. A group link lets up to 10 phones join within 3 days. Guests reach only this app.").assertIsDisplayed()
        composeRule.onNodeWithText(personal).assertDoesNotExist()
    }

    /**
     * Android only: the share footer says how to let guests' phones keep a copy only while the
     * owner's alone does. Off is the owner's choice, which that command would undo.
     */
    @Test
    fun testOnlyAnAppKeptForItsOwnerSaysHowToKeepGuestsCopies() {
        val machines = MutableStateFlow(listOf(machine))
        fun keepWarm(who: String?) {
            machines.value = listOf(machine.copy(apps = listOf(club.copy(keepWarm = who), budget)))
            composeRule.waitForIdle()
        }
        val nudge = "Only you keep a saved copy of Book Club for when your computer is asleep. To let guests keep one too, run this on its computer: ovenlight publish --slug book-club --keep-warm everyone"
        val starter = "With Pilot Light, a personal invite shows a copy of Book Club while your computer sleeps, until the person can join. A group link waits for your computer."
        keepWarm("owner")
        show(state(flow = machines), SharingPage.App(machine.id, "book-club"))
        text(nudge).assertIsDisplayed()
        text(starter).assertIsDisplayed()
        for (who in listOf("off", null)) {
            keepWarm(who)
            composeRule.onNodeWithText(nudge).assertDoesNotExist()
            composeRule.onNodeWithText(starter).assertDoesNotExist()
        }
        keepWarm("everyone")
        text("Guests’ phones keep a saved copy of Book Club, with what each of them opened, for when your computer is asleep.").assertIsDisplayed()
    }

    @Test
    fun testSelectingPeopleRemovesSeveralButNeverAppReview() {
        val reviewed = machine.copy(
            guests = machine.guests.copy(guests = machine.guests.guests + AdminGuest("n9", "p4", "App Review", "book-club", claimedAt = ago(2))),
        )
        show(state(listOf(reviewed)), SharingPage.People)
        // App Review joined last and opened nothing since, so it's last; its open review invite keeps it out of a selection.
        text("Those who opened your apps most recently come first. Removing someone also removes their devices from your Tailscale network.").assertIsDisplayed()
        assertEquals("the reason shows only while choosing", 0, composeRule.onAllNodesWithText(SharingCopy.cancelReview, substring = true).fetchSemanticsNodes().size)
        composeRule.onNodeWithText("Kim").performTouchInput { longClick() }
        composeRule.onNodeWithText("1 selected").assertIsDisplayed()
        composeRule.onNode(hasText("Kim") and isToggleable()).assertIsOn()
        composeRule.onNode(hasText("App Review") and isToggleable()).assertIsNotEnabled()
        text(SharingCopy.cancelReview).assertIsDisplayed()
        composeRule.onNodeWithText("Sam").performClick()
        composeRule.onNodeWithText("App Review").performClick()
        composeRule.onNodeWithText("2 selected").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Remove").performClick()
        inDialog("Remove 2 people?").assertIsDisplayed()
        inDialog("They can’t open your apps anymore, on any device, and their devices are removed from your Tailscale network.").assertIsDisplayed()
        inDialog("Remove").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("Remove 2 people"), confirmed)
        assertEquals(setOf("DELETE /v1/guests/p1?by=person", "DELETE /v1/guests/p2?by=person"), requests.map { it.line() }.toSet())
        assertEquals("listed again once, after both", 1, refreshes)
        composeRule.onNodeWithText("People").assertIsDisplayed()
    }

    @Test
    fun testAPersonsAppsAndDevices() {
        show(state(), SharingPage.Person(machine.id, "p1"))
        text("Book Club").assertIsDisplayed()
        assertEquals("the app, and the newer device", 2, composeRule.onAllNodesWithText("Opened today").fetchSemanticsNodes().size)
        text("Devices").assertIsDisplayed()
        text("Remove a device they no longer use, such as an old phone. It leaves your Tailscale network.").assertIsDisplayed()
        val first = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US).format(ago(120).atZone(ZoneId.systemDefault()))
        composeRule.onNodeWithContentDescription("Joined $first options").performScrollTo().performClick()
        composeRule.onNodeWithText("Remove").performClick()
        inDialog("Remove this device?").assertIsDisplayed()
        inDialog("Sam can’t open your apps on this device anymore, and it’s removed from your Tailscale network.").assertIsDisplayed()
        inDialog("Remove").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("Remove Sam’s device"), confirmed)
        assertEquals("the device that joined first", listOf("DELETE /v1/guests/n1"), requests.map { it.line() })
    }

    /** While a removal runs, the person's rows take no taps: their menus, Remove and This is someone else with them, come back as it ends. */
    @Test
    fun testAPersonsRowsWaitWhileARemovalRuns() {
        val gate = CompletableDeferred<Unit>()
        val sharing = SharingState(MutableStateFlow(listOf(machine)), client = {
            AdminClient(it.adminHost) { request -> requests += request; gate.await(); FetchResponse(200, """{"removed":[]}""".toByteArray()) }
        }, confirm = { true })
        show(sharing, SharingPage.Person(machine.id, "p1"))
        fun menus() = composeRule.onAllNodes(hasContentDescription("options", substring = true)).fetchSemanticsNodes().size
        assertEquals("the app's and each device's", 3, menus())
        composeRule.onNodeWithContentDescription("Book Club options").performScrollTo().performClick()
        composeRule.onNodeWithText("Remove").performClick()
        inDialog("Remove").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Removing").assertExists()
        assertEquals(0, menus())
        gate.complete(Unit)
        composeRule.waitForIdle()
        assertEquals(1, requests.size)
        assertEquals(3, menus())
    }

    /** Two devices that joined the same day are told apart by the time; one on a day of its own keeps the date alone. */
    @Test
    fun testDevicesJoinedTheSameDayAreToldApartByTime() {
        val morning = ago(3).atZone(ZoneId.systemDefault()).withHour(9).withMinute(5).toInstant()
        val evening = morning.plusSeconds(10 * 3600)
        val day = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)
        val time = DateTimeFormatter.ofPattern("MMM d, yyyy, h:mm\u00A0a", Locale.US)
        val twice = machine.copy(
            guests = machine.guests.copy(
                guests = machine.guests.guests + listOf(
                    AdminGuest("n5", "p2", "Kim", "book-club", claimedAt = morning, lastOpened = morning),
                    AdminGuest("n6", "p2", "Kim", "book-club", claimedAt = evening, lastOpened = evening),
                ),
            ),
        )
        show(state(listOf(twice)), SharingPage.Person(machine.id, "p2"))
        val zone = ZoneId.systemDefault()
        composeRule.onNodeWithContentDescription("Joined ${time.format(morning.atZone(zone))} options").performScrollTo()
        composeRule.onNodeWithContentDescription("Joined ${time.format(evening.atZone(zone))} options").performScrollTo()
        composeRule.onNodeWithContentDescription("Joined ${day.format(ago(30).atZone(zone))} options").performScrollTo()
    }

    /**
     * Android's composer stays over the link's screen while it holds links (MainActivity.receive),
     * and Send feedback with a send under way or a note keeps the link until it closes (AppModel.handleLink).
     */
    @Test
    fun testALinkWaitsForUnsentWork() {
        val composer = InviteComposer(machine, club)
        assertFalse("an invite not yet made gives way", composer.holdsLinks)
        composer.working = true
        assertTrue("one being made stays", composer.holdsLinks)
        composer.working = false
        composer.result = AdminShareResult(AdminInvite("i9", "Jo", "p9", "book-club", AdminInvite.sent, expires = now.plusSeconds(86_400)))
        assertTrue("its link shows only once", composer.holdsLinks)
        composer.linkUsed = true
        assertFalse("then the link goes on", composer.holdsLinks)
        // As the Sharesheet's own Copy, which answers nothing before Android 15.
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        val opened = System.currentTimeMillis()
        assertFalse("nothing copied since the Sharesheet opened", clipSetSince(clipboard, opened))
        clipboard.setPrimaryClip(ClipData.newPlainText("", "Join my app: https://ovenlight.app/i/x"))
        // Android's clipboard service stamps each clip it takes with System.currentTimeMillis, Robolectric's with uptime.
        ClipDescription::class.java.getMethod("setTimestamp", Long::class.javaPrimitiveType).invoke(clipboard.primaryClipDescription, opened + 5)
        assertTrue("copied there", clipSetSince(clipboard, opened))

        val draft = FeedbackDraft(screenshot = null, pageURL = null)
        assertFalse("Send feedback with no note gives way", draft.holdsLinks)
        draft.note.setTextAndPlaceCursorAtEnd("The chapter list stops scrolling.")
        assertTrue("a note stays", draft.holdsLinks)
        draft.result = FeedbackResult.Sent
        assertFalse("sent, it gives way", draft.holdsLinks)
        draft.note.setTextAndPlaceCursorAtEnd(" ")
        draft.result = null
        draft.sending = true
        assertTrue("a send under way stays", draft.holdsLinks)
    }

    /** The Sharesheet's open time lives with the composer, so a window made anew while it is up still sees a copy made there. */
    @Test
    fun testACopyMadeInTheSharesheetCountsAfterTheWindowIsMadeAnew() {
        val composer = InviteComposer(machine, club)
        composer.result = AdminShareResult(
            AdminInvite("i9", "Jo", "p9", "book-club", AdminInvite.sent, expires = now.plusSeconds(86_400)),
            link = "https://ovenlight.app/join#v=1", sentMessage = "Join my app: https://ovenlight.app/join#v=1",
        )
        var window by mutableStateOf(0)
        composeRule.setContent {
            OvenlightTheme { androidx.compose.runtime.key(window) { InviteComposerDialog(composer, state(), rememberCoroutineScope(), onDismiss = {}) } }
        }
        inDialog("Send invite").performClick()
        composeRule.waitForIdle()
        assertFalse("backing out of it sends nothing", composer.linkUsed)
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("", "Join my app: https://ovenlight.app/join#v=1"))
        ClipDescription::class.java.getMethod("setTimestamp", Long::class.javaPrimitiveType)
            .invoke(clipboard.primaryClipDescription, System.currentTimeMillis() + 5_000)
        window += 1
        composeRule.waitForIdle()
        // Android shows the clipboard only to a window with focus, which Robolectric's windows never get by themselves.
        focusEveryWindow()
        composeRule.waitForIdle()
        assertTrue("the copy there counts", composer.linkUsed)
    }

    @Test
    fun testTheComposerWarnsOfANameAlreadyUsed() {
        val composer = InviteComposer(machine, club)
        composeRule.setContent { OvenlightTheme { InviteComposerDialog(composer, state(), rememberCoroutineScope(), onDismiss = {}) } }
        inDialog("They see this name on the invite, and Book Club knows them by it. You send the invite yourself next, by message or QR code. It works once, on one phone, for 7 days.")
            .assertIsDisplayed()
        composeRule.onNodeWithText("Their name, like Sam").performTextInput("sam")
        announcedInDialog("Sam is already in the list below. Choose them there, or use a name that tells them apart, like Sam L.").assertIsDisplayed()
        inDialog("Create").assertIsNotEnabled()
        composeRule.onNodeWithText("sam").performTextReplacement("App Review")
        inDialog("App Review already has an invite. Use a name that tells them apart, like App Review L.").assertIsDisplayed()
        // Someone already shared with: App Review's unused review invite leaves it out.
        inDialog("Lee").assertIsDisplayed()
        inDialog("Invited").assertIsDisplayed()
        composeRule.checkAccessibility()
    }

    @Test
    fun testAnInviteForSomeoneNewCanBeSentAndCopiedOnce() {
        val link = "https://ovenlight.app/join#v=1&control=https%3A%2F%2Fcontrolplane.tailscale.com&key=tskey-auth-k1&owner=Dimitri&app=book-club&invite=i9&host=book-club.tail1.ts.net&name=Book+Club&to=Jo"
        answer = {
            FetchResponse(
                200,
                """{"invite":{"id":"i9","to":"Jo","person":"p9","app":"book-club","state":"sent","expires":"${now.plusSeconds(86_400 * 7)}"},"link":"$link","message":"I'm sharing Book Club with you. $link"}""".toByteArray(),
            )
        }
        val composer = InviteComposer(machine, club)
        composeRule.setContent { OvenlightTheme { InviteComposerDialog(composer, state(), rememberCoroutineScope(), onDismiss = {}) } }
        composeRule.onNodeWithText("Their name, like Sam").performTextInput("Jo ")
        inDialog("Jo sees this name on the invite, and Book Club knows them by it. You send the invite yourself next, by message or QR code. It works once, on one phone, for 7 days.")
            .assertIsDisplayed()
        inDialog("Create").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("Share Book Club with Jo"), confirmed)
        val sent = requests.single()
        assertEquals("POST /v1/invites", sent.line())
        val body = Json.parseToJsonElement(Buffer().also { sent.body!!.writeTo(it) }.readUtf8()).jsonObject
        assertEquals(mapOf("to" to "Jo", "app" to "book-club"), body.mapValues { it.value.jsonPrimitive.content })

        inDialog("Invite for Jo").assertIsDisplayed()
        composeRule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Invite for Jo")).assertExists()
        composeRule.onNodeWithContentDescription("Invite code").assertIsDisplayed()
        inDialog("Jo can join without your approval and reaches only Book Club. Until it’s used, the link works like a key, so send it privately.").assertIsDisplayed()
        inDialog("Send invite").performClick()
        val chooser = shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        @Suppress("DEPRECATION") // getParcelableExtra(String, Class) is API 33.
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals("the connector's message, which ends with the link", "I'm sharing Book Club with you. $link", send.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals("Book Club in Ovenlight", send.getStringExtra(Intent.EXTRA_SUBJECT))
        assertNull("nothing but the text carries the link", send.data)

        inDialog("Copy link").performClick()
        inDialog("Copied").assertIsDisplayed()
        inDialog("Copied").assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        val clip = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java).primaryClip!!
        assertEquals(link, clip.getItemAt(0).text)
        assertTrue("marked sensitive, so Android's preview hides the key", clip.description.extras!!.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        assertEquals("one invite", 1, requests.size)
    }

    /** A connector that lists "group" and "move" in `can`, with Kim joined through a group link still open. */
    private val groupMachine = machine.copy(
        guests = machine.guests.copy(
            guests = machine.guests.guests.map { if (it.person == "p2") it.copy(inviteId = "g1") else it },
            groupInvites = listOf(
                AdminInvite("g1", "Family chat", "", "book-club", AdminInvite.sent, expires = now.plusSeconds(86_400 * 2), group = true, joined = 1, places = 10),
                AdminInvite(
                    "g2", "Book club", "", "book-club", "canceled", expires = now.plusSeconds(86_400), group = true,
                    canceledWhy = "the link may have reached people outside the group",
                ),
            ),
            can = setOf("group", "move"),
        ),
    )

    /** The text of the one node whose text holds [part]. */
    private fun textHolding(part: String) =
        composeRule.onNode(hasText(part, substring = true)).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("")

    /** Runs [body] on a phone set to Arabic with its own digits, as times sit in English words that keep Western ones. */
    private fun inArabicDigits(body: () -> Unit) {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG-u-nu-arab"))
            body()
        } finally {
            Locale.setDefault(before)
        }
    }

    /** An invite's expiry time sits in English words, so it keeps Western digits on a phone set to another script's. */
    @Test
    @Config(qualifiers = "ar-rEG-w411dp-h891dp")
    fun testAnInvitesExpiryTimeKeepsWesternDigits() = inArabicDigits {
        val link = "https://ovenlight.app/join#v=1&control=https%3A%2F%2Fcontrolplane.tailscale.com&key=tskey-auth-k1&owner=Dimitri&app=book-club&invite=i9&host=book-club.tail1.ts.net&name=Book+Club&to=Jo"
        answer = {
            FetchResponse(
                200,
                """{"invite":{"id":"i9","to":"Jo","person":"p9","app":"book-club","state":"sent","expires":"${now.plusSeconds(86_400 * 7)}"},"link":"$link","message":"$link"}""".toByteArray(),
            )
        }
        val composer = InviteComposer(machine, club)
        composeRule.setContent { OvenlightTheme { InviteComposerDialog(composer, state(), rememberCoroutineScope(), onDismiss = {}) } }
        composeRule.onNodeWithText("Their name, like Sam").performTextInput("Jo")
        inDialog("Create").performClick()
        composeRule.waitForIdle()
        val line = textHolding("Works once. Expires")
        assertTrue(line, Regex(""".*, at [0-9]{1,2}:[0-9]{2}(\u00A0[AP]M)?\.""").matches(line))
    }

    /** As with an invite's expiry, the time feedback was sent keeps Western digits. */
    @Test
    @Config(qualifiers = "ar-rEG-w411dp-h891dp")
    fun testFeedbackTimesKeepWesternDigits() = inArabicDigits {
        show(state(), SharingPage.FeedbackItem(machine.id, "f1"))
        val line = textHolding(" at ")
        assertTrue(line, Regex("""[A-Z][a-z]{2} [0-9]{1,2}, [0-9]{4} at [0-9]{1,2}:[0-9]{2}(\u00A0[AP]M)?""").matches(line))
    }

    /** Android only: an older connector, which lists no `can`, isn't offered a group invite. */
    @Test
    fun testInviteAGroupShowsOnlyWhereTheConnectorCan() {
        val older = InviteComposer(machine, club)
        composeRule.setContent { OvenlightTheme { InviteComposerDialog(older, state(), rememberCoroutineScope(), onDismiss = {}) } }
        inDialog("Lee").assertIsDisplayed()
        composeRule.onNodeWithText(SharingCopy.inviteGroup).assertDoesNotExist()
    }

    /** Android only: a group invite is made by its label and shares the connector's message. */
    @Test
    fun testAGroupInviteSharesTheConnectorsMessage() {
        val link = "https://ovenlight.app/join#app=book-club&control=https%3A%2F%2Fcontrolplane.tailscale.com&group=1&host=book-club.tail1.ts.net&invite=g9&key=tskey-auth-k1&name=Book+Club&owner=Dimitri&v=2"
        answer = {
            FetchResponse(
                200,
                """{"invite":{"id":"g9","to":"Family chat","person":"","app":"book-club","state":"sent","expires":"${now.plusSeconds(86_400 * 3)}","group":true,"joined":0,"places":10},"link":"$link","message":"It works for up to 10 phones: $link"}""".toByteArray(),
            )
        }
        val composer = InviteComposer(groupMachine, club)
        composeRule.setContent { OvenlightTheme { InviteComposerDialog(composer, state(listOf(groupMachine)), rememberCoroutineScope(), onDismiss = {}) } }
        inDialog(SharingCopy.inviteGroup).performScrollTo().performClick()
        inDialog(SharingCopy.groupFooter).assertIsDisplayed()
        inDialog("Create").assertIsNotEnabled()
        composeRule.onNodeWithText(SharingCopy.groupName).performTextInput("Family chat ")
        inDialog("Create").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("Share Book Club with Family chat"), confirmed)
        val body = Json.parseToJsonElement(Buffer().also { requests.single().body!!.writeTo(it) }.readUtf8()).jsonObject
        assertEquals(mapOf("group" to "Family chat", "app" to "book-club"), body.mapValues { it.value.jsonPrimitive.content })
        inDialog("Invite for Family chat").assertIsDisplayed()
        composeRule.onNode(hasText(SharingCopy.groupPlaces(10), substring = true) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        inDialog(SharingCopy.groupResult("Book Club")).performScrollTo().assertIsDisplayed()
        inDialog("Send invite").performClick()
        val chooser = shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).nextStartedActivity
        @Suppress("DEPRECATION") // getParcelableExtra(String, Class) is API 33.
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals("It works for up to 10 phones: $link", send.getStringExtra(Intent.EXTRA_TEXT))
    }

    /** Android only: group links list with how many joined, and a canceled one says why, with nothing to cancel. */
    @Test
    fun testGroupLinksListAndACanceledOneSaysWhy() {
        show(state(listOf(groupMachine)), SharingPage.App(machine.id, "book-club"))
        text("Family chat").assertIsDisplayed()
        text("Group, 1 of 10 joined, expires in 2 days").assertIsDisplayed()
        text("Canceled: the link may have reached people outside the group.").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Book club options").assertDoesNotExist()
    }

    /**
     * Removing someone who joined through a group link still open says the connector cancels it,
     * after the removal and before their unused invites, with a single Remove. From one app, from
     * every app and for one device, where it ends the message. The list then says why the link went.
     */
    @Test
    fun testRemovingAGroupJoinerSaysTheLinkCloses() {
        val one = "The group link they joined with is canceled, so no one else can join with it."
        val two = "The group links they joined with are canceled, so no one else can join with them."
        val devices = "Each of their devices is also removed from your Tailscale network unless it has another of your apps."
        val team = AdminInvite("g3", "Team", "", "book-club", AdminInvite.sent, expires = now.plusSeconds(86_400 * 2), group = true, joined = 1, places = 10)
        val joined = groupMachine.copy(
            guests = groupMachine.guests.copy(
                guests = groupMachine.guests.guests.map {
                    when (it.deviceId) {
                        "n1" -> it.copy(inviteId = "g1")
                        "n4" -> it.copy(inviteId = "g3")
                        else -> it
                    }
                },
                invites = groupMachine.guests.invites + AdminInvite("i5", "Sam", "p1", "book-club", AdminInvite.sent, expires = now.plusSeconds(86_400)),
                groupInvites = groupMachine.guests.groupInvites + team,
            ),
        )
        val machines = MutableStateFlow(listOf(joined))
        answer = { request ->
            // The connector cancels the link Kim joined with, which the list shows once it's read again.
            if (request.url.encodedPath == "/v1/guests/p2") {
                machines.value = listOf(
                    joined.copy(
                        guests = joined.guests.copy(
                            guests = joined.guests.guests.filter { it.person != "p2" },
                            groupInvites = joined.guests.groupInvites.map {
                                if (it.id == "g1") it.copy(state = "canceled", canceledWhy = "you removed someone who joined with it") else it
                            },
                        ),
                    ),
                )
            }
            FetchResponse(200, """{"removed":[]}""".toByteArray())
        }
        show(state(flow = machines), SharingPage.App(machine.id, "book-club"))
        composeRule.onNodeWithContentDescription("Sam options").performClick()
        composeRule.onNodeWithText("Remove Sam from Book Club").performClick()
        inDialog("Sam can’t open Book Club anymore, on any device. $devices $two Their unused invites to Book Club are canceled too.").assertIsDisplayed()
        inDialog("Cancel").performClick()

        composeRule.onNodeWithContentDescription("Kim options").performClick()
        composeRule.onNodeWithText("Remove Kim from Book Club").performClick()
        inDialog("Kim can’t open Book Club anymore, on any device. $devices $one").assertIsDisplayed()
        inDialog("Remove").performClick()
        composeRule.waitForIdle()
        assertEquals("the removal alone", listOf("DELETE /v1/guests/p2?app=book-club&by=person"), requests.map { it.line() })
        text("Canceled: you removed someone who joined with it.").assertIsDisplayed()

        // Sam's first device joined with the link now canceled, and the other with Team, still open.
        text("Sam").performClick()
        val second = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US).format(ago(63).atZone(ZoneId.systemDefault()))
        composeRule.onNodeWithContentDescription("Joined $second options").performScrollTo().performClick()
        composeRule.onNodeWithText("Remove").performClick()
        inDialog("Sam can’t open your apps on this device anymore, and it’s removed from your Tailscale network. $one").assertIsDisplayed()
        inDialog("Cancel").performClick()
        text("Remove Sam").performClick()
        inDialog("Sam can’t open your apps anymore, on any device, and their devices are removed from your Tailscale network. $one Their unused invites are canceled too.")
            .assertIsDisplayed()
    }

    /** Android only: "This is someone else" moves a device to someone new or someone shared with, and shows the connector's refusal. */
    @Test
    fun testADeviceMovesToSomeoneElse() {
        val machines = MutableStateFlow(listOf(machine))
        show(state(flow = machines), SharingPage.Person(machine.id, "p2"))
        text("Remove Kim").assertIsDisplayed()
        composeRule.onNodeWithText(SharingCopy.thisIsSomeoneElse).assertDoesNotExist()

        answer = { FetchResponse(400, """{"error":"someone here is already called Lee","code":"bad_request"}""".toByteArray()) }
        machines.value = listOf(groupMachine)
        text(SharingCopy.thisIsSomeoneElse).performClick()
        inDialog("Who uses Kim’s device?").assertIsDisplayed()
        inDialog("Kim’s device moves with all its apps. Apps see the new name from now on, and keep what was done on this device.").assertIsDisplayed()
        inDialog("Move").assertIsNotEnabled()
        inDialog("Sam").performClick()
        // One choice of several, as TalkBack reads it.
        inDialog("Sam").assertIsSelected().assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assert(hasParent(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup)))
        inDialog("Kim’s device moves with all its apps. Apps see Sam from now on. What was done in an app on this device stays behind.").assertIsDisplayed()
        composeRule.onNodeWithText("Their name, like Sam").performTextInput("Lee")
        // Lee is someone shared with already, so Move waits rather than being refused after the screen lock.
        announcedInDialog("Lee is already in the list above. Choose them there, or use a name that tells them apart, like Lee L.").assertIsDisplayed()
        inDialog("Move").assertIsNotEnabled()
        // Kim's own name: Kim has no invite here, but already has this device.
        composeRule.onNode(hasSetTextAction()).performTextReplacement("Kim")
        announcedInDialog("Kim already has this device. To move it to another Kim, use a name that tells them apart, like Kim L.").assertIsDisplayed()
        inDialog("Move").assertIsNotEnabled()
        composeRule.onNode(hasSetTextAction()).performTextReplacement("Lea")
        inDialog("Move").performClick()
        composeRule.waitForIdle()
        inDialog("Someone here is already called Lee").assertIsDisplayed()
        assertEquals(listOf("Move Kim’s device to Lea"), confirmed)

        answer = { FetchResponse(200, """{"from":"Kim","to":"Sam","person":"p1","guests":[]}""".toByteArray()) }
        inDialog("Sam").performClick()
        inDialog("Move").performClick()
        composeRule.waitForIdle()
        val moves = requests.filter { it.url.encodedPath == "/v1/guests/n2/move" }
        val bodies = moves.map { request -> Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject.mapValues { it.value.jsonPrimitive.content } }
        assertEquals(listOf(mapOf("to" to "Lea"), mapOf("person" to "p1")), bodies)
        composeRule.onNodeWithText("Who uses Kim’s device?").assertDoesNotExist()
    }

    /**
     * The move's answer shows even when the refresh after it takes the person off the list, as
     * when their only device went to someone already shared with: the sheet keeps the machine and
     * the person as they were when it opened, with Done in place of Move.
     */
    @Test
    fun testAMoveThatDropsThePersonStillShowsWhatWentWrong() {
        val machines = MutableStateFlow(listOf(groupMachine))
        val moved = groupMachine.copy(
            guests = groupMachine.guests.copy(guests = groupMachine.guests.guests.map { if (it.person == "p2") it.copy(person = "p1", name = "Sam") else it }),
        )
        show(state(flow = machines).copy(refresh = { machines.value = listOf(moved) }), SharingPage.Person(machine.id, "p2"))
        answer = { FetchResponse(200, """{"from":"Kim","to":"Sam","person":"p1","guests":[],"errors":["moved, but saving that failed; run `ovenlight doctor`"]}""".toByteArray()) }
        text(SharingCopy.thisIsSomeoneElse).performClick()
        inDialog("Sam").performClick()
        inDialog("Move").performClick()
        composeRule.waitForIdle()
        assertEquals("the refresh took Kim off the list", listOf(moved), machines.value)
        inDialog("Who uses Kim’s device?").assertIsDisplayed()
        inDialog("Moved, but saving that failed; run ovenlight doctor").assertIsDisplayed()
        composeRule.onNodeWithText("Move").assertDoesNotExist()
        inDialog("Done").assertIsDisplayed()
        composeRule.onNodeWithText("Not shared anymore").assertDoesNotExist()
        inDialog("Done").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Who uses Kim’s device?").assertDoesNotExist()
    }

    /** Android only: the lock takes the screen apart, and the move sheet open on a person's page comes back open. */
    @Test
    fun testTheMoveSheetComesBackAfterTheLock() {
        val place = SharingPlace(SharingPage.List).apply { pages += SharingPage.Person(machine.id, "p2") }
        var locked by mutableStateOf(false)
        composeRule.setContent { OvenlightTheme { if (!locked) SharingScreen(state(flow = MutableStateFlow(listOf(groupMachine))), place, onClose = {}, scope = rememberCoroutineScope()) } }
        text(SharingCopy.thisIsSomeoneElse).performClick()
        inDialog("Who uses Kim’s device?").assertIsDisplayed()
        assertEquals("Kim", place.moving?.person?.name)
        composeRule.runOnIdle { locked = true }
        composeRule.runOnIdle { locked = false }
        inDialog("Who uses Kim’s device?").assertIsDisplayed()
    }

    /** Android only: what the move sheet held, a chosen person or a typed name, comes back through the lock as the root keeps it. */
    @Test
    fun testTheMoveSheetKeepsItsChoiceThroughTheLock() {
        val place = SharingPlace(SharingPage.List).apply { pages += SharingPage.Person(machine.id, "p2") }
        var locked by mutableStateOf(false)
        composeRule.setContent {
            OvenlightTheme {
                val saved = rememberSaveableStateHolder()
                if (!locked) {
                    saved.SaveableStateProvider("root") {
                        SharingScreen(state(flow = MutableStateFlow(listOf(groupMachine))), place, onClose = {}, scope = rememberCoroutineScope())
                    }
                }
            }
        }
        fun lock() {
            composeRule.runOnIdle { locked = true }
            composeRule.runOnIdle { locked = false }
        }
        text(SharingCopy.thisIsSomeoneElse).performClick()
        inDialog("Sam").performClick()
        lock()
        inDialog("Move").assertIsEnabled()
        composeRule.onNode(hasSetTextAction()).performTextReplacement("Lea")
        lock()
        composeRule.onNode(hasSetTextAction()).assertTextContains("Lea")
    }

    /** Android only: a move that went with errors comes back through the lock as it was, with what went wrong and Done, never Move again. */
    @Test
    fun testAMoveWithErrorsStaysDoneThroughTheLock() {
        val place = SharingPlace(SharingPage.List).apply { pages += SharingPage.Person(machine.id, "p2") }
        var locked by mutableStateOf(false)
        answer = { FetchResponse(200, """{"from":"Kim","to":"Sam","person":"p1","guests":[],"errors":["moved, but saving that failed; run `ovenlight doctor`"]}""".toByteArray()) }
        composeRule.setContent { OvenlightTheme { if (!locked) SharingScreen(state(flow = MutableStateFlow(listOf(groupMachine))), place, onClose = {}, scope = rememberCoroutineScope()) } }
        text(SharingCopy.thisIsSomeoneElse).performClick()
        inDialog("Sam").performClick()
        inDialog("Move").performClick()
        composeRule.waitForIdle()
        inDialog("Done").assertIsDisplayed()
        composeRule.runOnIdle { locked = true }
        composeRule.runOnIdle { locked = false }
        inDialog("Moved, but saving that failed; run ovenlight doctor").assertIsDisplayed()
        inDialog("Done").assertIsDisplayed()
        composeRule.onNodeWithText("Move").assertDoesNotExist()
        assertEquals("moved once", 1, requests.count { it.url.encodedPath == "/v1/guests/n2/move" })
    }

    /** The screen opens where its place says, as after the lock took it apart. */
    @Test
    fun testTheScreenComesBackToItsPage() {
        val place = SharingPlace(SharingPage.List)
        place.pages += SharingPage.App(machine.id, "book-club")
        show(state(), place)
        composeRule.onNodeWithText("Share Book Club…").assertIsDisplayed()
        composeRule.runOnIdle { place.pages.removeAt(place.pages.lastIndex) }
        composeRule.onNodeWithText("Apps").assertIsDisplayed()
    }

    /** Android only: the lock takes the screen apart, and its page comes back scrolled as it was. */
    @Test
    @Config(qualifiers = "w411dp-h480dp")
    fun testAPageComesBackScrolledAfterTheLock() {
        val place = SharingPlace(SharingPage.App(machine.id, "book-club"))
        var locked by mutableStateOf(false)
        composeRule.setContent { OvenlightTheme { if (!locked) SharingScreen(state(), place, onClose = {}, scope = rememberCoroutineScope()) } }
        val offset = { composeRule.onNode(hasScrollAction()).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value() }
        text("Review invite, expires ${machine.guests.invites[1].expiresIn()}")
        val scrolled = offset()
        assertTrue(scrolled > 0f)
        composeRule.runOnIdle { locked = true }
        composeRule.runOnIdle { locked = false }
        assertEquals(scrolled, offset())
    }

    /** The link shows only once, so closing a new invite before it's sent or copied asks first. */
    @Test
    fun testClosingAnUnsentInviteAsksFirst() {
        val link = "https://ovenlight.app/join#v=1&invite=i9"
        answer = {
            FetchResponse(
                200,
                """{"invite":{"id":"i9","to":"Jo","person":"p9","app":"book-club","state":"sent","expires":"${now.plusSeconds(86_400)}"},"link":"$link","message":"$link"}""".toByteArray(),
            )
        }
        var dismissed = 0
        composeRule.setContent { OvenlightTheme { InviteComposerDialog(InviteComposer(machine, club), state(), rememberCoroutineScope(), onDismiss = { dismissed += 1 }) } }
        composeRule.onNodeWithText("Their name, like Sam").performTextInput("Jo")
        inDialog("Create").performClick()
        inDialog("Invite for Jo").assertIsDisplayed()
        val close = composeRule.onNodeWithContentDescription("Close")
        close.performClick()
        inDialog("Close without sending?").assertIsDisplayed()
        inDialog("This link won’t show again. The invite stays open until it expires, and you can cancel it in People & sharing.").assertIsDisplayed()
        inDialog("Keep").performClick()
        inDialog("Close without sending?").assertDoesNotExist()
        assertEquals(0, dismissed)
        close.performClick()
        inDialog("Close").performClick()
        assertEquals(1, dismissed)
        // Copied, the link is safe: closing goes at once.
        inDialog("Copy link").performClick()
        close.performClick()
        inDialog("Close without sending?").assertDoesNotExist()
        assertEquals(2, dismissed)
    }

    /** The invite counts as sent when the Sharesheet says an app was picked, not when it opens: backing out of it leaves the link unsent, so closing still asks. */
    @Test
    fun testAnInviteCountsAsSentOnlyWhenTheShareSheetCompletes() {
        val link = "https://ovenlight.app/join#v=1&invite=i9"
        answer = {
            FetchResponse(
                200,
                """{"invite":{"id":"i9","to":"Jo","person":"p9","app":"book-club","state":"sent","expires":"${now.plusSeconds(86_400)}"},"link":"$link","message":"$link"}""".toByteArray(),
            )
        }
        var dismissed = 0
        composeRule.setContent { OvenlightTheme { InviteComposerDialog(InviteComposer(machine, club), state(), rememberCoroutineScope(), onDismiss = { dismissed += 1 }) } }
        composeRule.onNodeWithText("Their name, like Sam").performTextInput("Jo")
        inDialog("Create").performClick()
        inDialog("Send invite").performClick()
        val close = composeRule.onNodeWithContentDescription("Close")
        close.performClick()
        inDialog("Close without sending?").assertIsDisplayed()
        inDialog("Keep").performClick()

        val application = RuntimeEnvironment.getApplication()
        val chooser = shadowOf(application).nextStartedActivity
        chooser.getParcelableExtra(Intent.EXTRA_CHOOSER_RESULT_INTENT_SENDER, IntentSender::class.java)!!.sendIntent(application, 0, null, null, null)
        shadowOf(Looper.getMainLooper()).idle()
        close.performClick()
        inDialog("Close without sending?").assertDoesNotExist()
        assertEquals(1, dismissed)
    }

    /**
     * The count is of feedback newer than the newest the inbox showed when last opened, with no
     * number once there's none new; the inbox pulls to refresh.
     */
    @Test
    fun testTheFeedbackCountShowsOnlyNewOnes() {
        val older = AdminFeedback("f0", now.minusSeconds(7_200), "book-club", "Kim", "guest", note = "The cover is blurry.")
        val two = machine.copy(feedback = machine.feedback + older)
        assertEquals("before the inbox was ever opened, all of it", 2, SharingList.newFeedback(two.feedback, seen = null))
        assertEquals(1, SharingList.newFeedback(two.feedback, seen = older.at))
        assertEquals(0, SharingList.newFeedback(two.feedback, seen = machine.feedback[0].at))
        var seen by mutableStateOf<Instant?>(older.at)
        val base = state(listOf(two))
        val place = SharingPlace(SharingPage.List)
        composeRule.setContent {
            OvenlightTheme { SharingScreen(base.copy(feedbackSeen = seen, seeFeedback = { seen = it }), place, onClose = {}, scope = rememberCoroutineScope()) }
        }
        val row = hasText("Feedback") and hasClickAction()
        composeRule.onNode(row and hasText("1")).performScrollTo().performClick()
        text("The cover is blurry.").assertIsDisplayed()
        assertEquals("opening it sees up to the newest", machine.feedback[0].at, seen)
        val before = refreshes
        composeRule.onNode(hasScrollAction()).performTouchInput { swipeDown() }
        composeRule.waitForIdle()
        assertTrue("it pulls to refresh", refreshes > before)
        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.onNode(row).performScrollTo().assertIsDisplayed()
        composeRule.onNode(row and (hasText("1") or hasText("2"))).assertDoesNotExist()

        // One app's inbox, from its People page, sees up to its newest too, unless another app
        // has unseen feedback from before that newest, whose count moving the mark would lose.
        val earlier = AdminFeedback("f2", now.minusSeconds(3_600), "garden", "Kim", "guest", note = "Add the bean rows.")
        val later = AdminFeedback("f3", now.minusSeconds(600), "garden", "Kim", "guest", note = "And the peas.")
        val machines = base.machines as MutableStateFlow
        machines.value = listOf(two.copy(feedback = two.feedback + earlier))
        seen = older.at
        composeRule.runOnIdle { place.pages += SharingPage.Feedback(two.id, "book-club") }
        text("The cover is blurry.").assertIsDisplayed()
        assertEquals("Garden's earlier one is still new", older.at, seen)
        composeRule.onNodeWithContentDescription("Back").performClick()
        machines.value = listOf(two.copy(feedback = two.feedback + later))
        composeRule.runOnIdle { place.pages += SharingPage.Feedback(two.id, "book-club") }
        text("The cover is blurry.").assertIsDisplayed()
        assertEquals("Garden's later one stays new as the mark moves", machine.feedback[0].at, seen)
    }

    /**
     * An expired starter's screen offers no Try again, which can't help, and Back to apps is its
     * one button, as joining's is for an invite that ran out. Can't reach within the expiry keeps
     * Try again.
     */
    @Test
    fun testAnExpiredStartersScreenOffersNoTryAgain() {
        val starter = WebApp(
            name = "Coach", startURL = URI("https://coach.other.ts.net/"), membershipID = "m1", sharedBy = "Sam",
            starterExpires = Instant.now().plusSeconds(3600),
        )
        var app by mutableStateOf(starter)
        composeRule.setContent {
            OvenlightTheme {
                val cover = Cover.of(null, loaded = false, copyShown = false, AppLoadGate.Unreachable, null, app, ownerEnabled = true) { "asleep" }
                CantReachView(cover as Cover.CantReach, app.name, retry = {}, close = {})
            }
        }
        val filled = composeRule.onNodeWithText("Try again").assertExists("Can't reach keeps Try again").getUnclippedBoundsInRoot()
        app = starter.copy(starterExpires = Instant.now().minusSeconds(1))
        composeRule.onNodeWithText("This invite no longer works").assertExists()
        composeRule.onNodeWithText("Try again").assertDoesNotExist()
        val back = composeRule.onNodeWithText("Back to apps").assertHasClickAction().getUnclippedBoundsInRoot()
        assertEquals("Back to apps is the filled button Try again was", filled.size, back.size)
    }

    /** The owner's Can't reach names ovenlight doctor in monospace, as it's typed. */
    @Test
    fun testCantReachSetsTheCommandInAMonospacedFace() {
        val own = WebApp(name = "Book Club", startURL = URI("https://book-club.tail1.ts.net/"), discovered = true)
        val detail = ConnectionCopy.cantReachDetail(own)
        assertEquals("Your computer may be asleep or offline. Wake it, or run ovenlight doctor on it, then try again.", detail)
        composeRule.setContent { OvenlightTheme { LoadErrorView(R.drawable.ic_computer, ConnectionCopy.cantReach(own.name), detail, retry = {}, close = {}) } }
        val shown = composeRule.onNodeWithText(detail).fetchSemanticsNode().config[SemanticsProperties.Text].single()
        val start = detail.indexOf("ovenlight doctor")
        assertEquals(
            listOf(androidx.compose.ui.text.AnnotatedString.Range(androidx.compose.ui.text.SpanStyle(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace), start, start + "ovenlight doctor".length)),
            shown.spanStyles,
        )
    }

    /**
     * Share says the phone's own connection is down before it asks for the screen lock, as Can't
     * reach does. A node that's retrying is up, and only its computers didn't answer: that's
     * the computer's side, so neither says so then.
     */
    @Test
    fun testCantReachSaysWhenThePhoneNeverConnected() {
        val detail = "Ovenlight couldn’t connect. Check that you’re online, then try again."
        val own = WebApp(name = "Book Club", startURL = URI("https://book-club.tail1.ts.net/"), discovered = true)
        assertEquals(detail, ConnectionCopy.cantReachDetail(own, neverConnected = true))
        assertEquals("a guest hears it too", detail, ConnectionCopy.cantReachDetail(own.copy(membershipID = "m1", sharedBy = "Riley"), neverConnected = true))
        CopyRules.assertNeutral(detail)
        assertTrue(AppLoadGate.neverConnected(NodeState.Starting))
        assertTrue(AppLoadGate.neverConnected(NodeState.Connecting))
        assertFalse("its computers didn't answer", AppLoadGate.neverConnected(NodeState.Retrying(3)))
        var owner by mutableStateOf<NodeState>(NodeState.Connecting)
        val composer = InviteComposer(machine, club)
        composeRule.setContent {
            OvenlightTheme { InviteComposerDialog(composer, state().copy(isAvailable = false, ownerState = owner), rememberCoroutineScope(), onDismiss = {}) }
        }
        composeRule.onNodeWithText("Their name, like Sam").performTextInput("Jo")
        inDialog("Create").performClick()
        inDialog(detail).assertIsDisplayed()
        assertEquals("no screen lock, and nothing sent", emptyList<String>(), confirmed)
        assertTrue(requests.isEmpty())
        owner = NodeState.Retrying(3)
        inDialog("Create").performClick()
        composeRule.waitForIdle()
        assertEquals("the screen lock", 1, confirmed.size)
        assertTrue("then the computer is asked", requests.isNotEmpty())
        inDialog(detail).assertDoesNotExist()
    }

    /**
     * A Create that failed says why under the name until the name changes: then the footer is the name's again, with any namesake
     * warning that says why Create waits. The name edited back to the one it failed for doesn't bring the error back.
     */
    @Test
    fun testAFailedCreatesErrorGoesWithTheNameItWasFor() {
        val composer = InviteComposer(machine, club)
        composeRule.setContent {
            OvenlightTheme { InviteComposerDialog(composer, state().copy(isAvailable = false, ownerState = NodeState.Connecting), rememberCoroutineScope(), onDismiss = {}) }
        }
        val field = composeRule.onNodeWithText("Their name, like Sam")
        field.performTextInput("Jo")
        inDialog("Create").performClick()
        inDialog(ConnectionCopy.notConnected).assertIsDisplayed()
        field.performTextInput("e")
        composeRule.onNode(hasText("Joe sees this name", substring = true) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        inDialog(ConnectionCopy.notConnected).assertDoesNotExist()
        field.performTextReplacement("Jo")
        composeRule.onNode(hasText("Jo sees this name", substring = true) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        inDialog(ConnectionCopy.notConnected).assertDoesNotExist()
        inDialog("Create").performClick()
        inDialog(ConnectionCopy.notConnected).assertIsDisplayed()
        field.performTextReplacement("Sam")
        composeRule.onNode(hasText("Sam is already in the list below.", substring = true) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        inDialog(ConnectionCopy.notConnected).assertDoesNotExist()
    }

    /**
     * A Create that fails after its name or form changed while it worked says nothing: the error
     * was for what it was asked with, which the change already let go. Unchanged, it says why.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun testAFailedCreateChangedWhileItWorkedSaysNothing() = runTest {
        var gate = CompletableDeferred<Unit>()
        val sharing = SharingState(MutableStateFlow(listOf(groupMachine)), client = {
            AdminClient(it.adminHost) { gate.await(); FetchResponse(400, """{"error":"that name is taken","code":"bad_request"}""".toByteArray()) }
        })
        val composer = InviteComposer(groupMachine, club)
        suspend fun failsAfter(change: () -> Unit): String? {
            gate = CompletableDeferred()
            composer.name.setTextAndPlaceCursorAtEnd("Quinn")
            composer.grouping = false
            val create = launch { composer.create(null, sharing) { it } }
            runCurrent()
            assertTrue("under way", composer.working)
            change()
            gate.complete(Unit)
            create.join()
            return composer.error
        }
        assertNull("the name edited", failsAfter { composer.name.setTextAndPlaceCursorAtEnd("Quinn L") })
        assertNull("the group form opened", failsAfter { composer.grouping = true })
        assertEquals("That name is taken", failsAfter {})
    }

    /** Android only: a Create that failed on the group form says why there only, and one that failed for a person doesn't follow onto the group form. */
    @Test
    fun testAFailedCreatesErrorStaysOnItsForm() {
        val composer = InviteComposer(groupMachine, club)
        composeRule.setContent {
            OvenlightTheme { InviteComposerDialog(composer, state(listOf(groupMachine)).copy(isAvailable = false, ownerState = NodeState.Connecting), rememberCoroutineScope(), onDismiss = {}) }
        }
        inDialog(SharingCopy.inviteGroup).performScrollTo().performClick()
        composeRule.onNodeWithText(SharingCopy.groupName).performTextInput("Family chat")
        inDialog("Create").performClick()
        inDialog(ConnectionCopy.notConnected).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Back").performClick()
        inDialog("Their name, like Sam").assertIsDisplayed()
        inDialog(ConnectionCopy.notConnected).assertDoesNotExist()
        composeRule.onNodeWithText("Their name, like Sam").performTextInput("Jo")
        inDialog("Create").performClick()
        inDialog(ConnectionCopy.notConnected).assertIsDisplayed()
        inDialog(SharingCopy.inviteGroup).performScrollTo().performClick()
        inDialog(SharingCopy.groupFooter).assertIsDisplayed()
        inDialog(ConnectionCopy.notConnected).assertDoesNotExist()
    }

    @Test
    fun testAScreenshotThatWontLoadSaysSo() {
        answer = { FetchResponse(404, """{"error":"no screenshot","code":"not_found"}""".toByteArray()) }
        show(state(), SharingPage.FeedbackItem(machine.id, "f1"))
        text("Couldn’t load the screenshot.").assertIsDisplayed()
        assertEquals(listOf("GET /v1/feedback/f1/screenshot"), requests.map { it.line() })
        val image = Bitmap.createBitmap(30, 60, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(255, 165, 0)) }
        answer = { FetchResponse(200, ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()) }
        text("Try again").performClick()
        // The bytes decode off the main thread, which waitForIdle doesn't wait for.
        composeRule.waitUntil(timeoutMillis = 5_000) { composeRule.onAllNodes(hasContentDescription("Screenshot")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(2, requests.size)
        composeRule.onNodeWithContentDescription("Screenshot").assertIsDisplayed()
    }

    /** A crafted screenshot far taller than wide (3 by 3000) asks the scrolling column for a height Compose can't represent. */
    @Test
    fun testATallScreenshotOpensWithoutCrashing() {
        val image = Bitmap.createBitmap(3, 3000, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(255, 165, 0)) }
        val png = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        answer = { FetchResponse(200, png) }
        show(state(), SharingPage.FeedbackItem(machine.id, "f1"))
        composeRule.waitUntil(timeoutMillis = 5_000) { composeRule.onAllNodes(hasContentDescription("Screenshot")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun testTheInviteCodeReadsBackAsItsLink() {
        val link = "https://ovenlight.app/join#v=1&key=tskey-auth-kLongEnoughToNeedAFewModules0123456789&owner=Dimitri&app=book-club&invite=i9&host=book-club.tail1.ts.net&to=Jo"
        val code = QRCode.image(link)!!
        // Scaled up and given a quiet zone, as the white plate draws it.
        val drawn = Bitmap.createBitmap(code.width * 10 + 80, code.height * 10 + 80, Bitmap.Config.ARGB_8888)
        Canvas(drawn).apply {
            drawColor(Color.WHITE)
            drawBitmap(Bitmap.createScaledBitmap(code, code.width * 10, code.height * 10, false), 40f, 40f, null)
        }
        val pixels = IntArray(drawn.width * drawn.height).also { drawn.getPixels(it, 0, drawn.width, 0, 0, drawn.width, drawn.height) }
        val read = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(drawn.width, drawn.height, pixels))))
        assertEquals(link, read.text)
        assertEquals("M", read.resultMetadata[com.google.zxing.ResultMetadataType.ERROR_CORRECTION_LEVEL])
    }

    /**
     * A change under way is said as it starts and named on its progress, since the control that
     * had TalkBack's focus went with it. A person's page is one scrolling column, composed whole,
     * so its removal row says it itself, where the iPhone's row leaves that to its page.
     */
    @Test
    fun testAChangeUnderWayIsSaidAndNamed() {
        val gate = CompletableDeferred<Unit>()
        val sharing = SharingState(MutableStateFlow(listOf(machine)), client = {
            AdminClient(it.adminHost) { request -> requests += request; gate.await(); FetchResponse(200, """{"removed":[]}""".toByteArray()) }
        })
        show(sharing, SharingPage.Person(machine.id, "p2"))
        text("Remove Kim").performClick()
        inDialog("Remove").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Removing").assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        gate.complete(Unit)
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Removing").assertDoesNotExist()
    }

    /**
     * A page opened again while the cancelled load of the one before is still out gets its
     * screenshot from that load. One that went keeps nothing, marks nothing failed, and leaves
     * the next load free to fetch. Android's fetch ends with its page, so the load still out is
     * one decoding, and a page that asks again while the fetch ends fetches it itself.
     */
    @Test
    fun testAScreenshotAskedForAgainComesFromTheLoadStillOut() = runBlocking {
        val image = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(255, 165, 0)) }
        val png = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        var fetched = 0
        var reply: CompletableDeferred<Unit>? = null
        val client = AdminClient(machine.adminHost) {
            fetched += 1
            reply?.await()
            FetchResponse(200, png)
        }
        val decoding = java.util.concurrent.Semaphore(0)
        val decoded = java.util.concurrent.Semaphore(0)
        val shots = ScreenshotCache(decode = { data, size ->
            decoding.release()
            decoded.acquire()
            IconDecoder.decode(data, size.pixels)
        })
        val screen = ScreenshotCache.Size.Screen
        // Each one runs to its decode, which waits for decoded.
        fun open(): Job = launch(start = CoroutineStart.UNDISPATCHED) { shots.load("f1", screen, client) }.also { decoding.acquire() }

        val gone = open()
        gone.cancel()
        val now = launch(start = CoroutineStart.UNDISPATCHED) { shots.load("f1", screen, client) }
        decoded.release()
        gone.join()
        now.join()
        assertNotNull("the page open now", shots.image("f1", screen))

        shots.release("f1")
        val closed = open()
        closed.cancel()
        launch(start = CoroutineStart.UNDISPATCHED) { shots.load("f1", screen, client) }.cancel()
        shots.release("f1")
        decoded.release()
        closed.join()
        assertNull("opened again and gone again", shots.image("f1", screen))
        assertFalse(shots.failed("f1", screen))

        val next = open()
        decoded.release()
        next.join()
        assertNotNull(shots.image("f1", screen))
        assertEquals(3, fetched)

        shots.release("f1")
        reply = CompletableDeferred()
        val ended = launch { shots.load("f1", screen, client) }
        while (fetched < 4) yield()
        ended.cancel()
        val after = launch(start = CoroutineStart.UNDISPATCHED) { shots.load("f1", screen, client) }
        ended.join()
        while (fetched < 5) yield()
        reply.complete(Unit)
        decoded.release()
        after.join()
        assertNotNull("its fetch ended with the page that went, so the page open now fetched it", shots.image("f1", screen))
        assertFalse(shots.failed("f1", screen))
    }

    /**
     * A page that goes takes its ask with it, for a thumbnail too: a row that asked again while
     * the first row's load was out, both gone as that fetch ends, marks nothing failed, and the
     * next row fetches it. A row that goes as the decode ends, before its own wait runs again,
     * counts as gone at once: nothing kept for it, and nothing failed.
     */
    @Test
    fun testAThumbnailAskedForAgainByARowThatWentMarksNothingFailed() = runBlocking {
        val image = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(255, 165, 0)) }
        val png = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        var fetched = 0
        var reply = CompletableDeferred<Unit>()
        val client = AdminClient(machine.adminHost) {
            fetched += 1
            reply.await()
            FetchResponse(200, png)
        }
        var whileDecoding = {}
        var decodes = true
        // Decoding on this thread, so a row can go between the decode's end and its own wait's.
        val shots = ScreenshotCache(
            decode = { data, size -> whileDecoding(); if (decodes) IconDecoder.decode(data, size.pixels) else null },
            decodeOn = EmptyCoroutineContext,
        )
        val thumbnail = ScreenshotCache.Size.Thumbnail
        val first = launch(start = CoroutineStart.UNDISPATCHED) { shots.load("f1", thumbnail, client) }
        val again = launch(start = CoroutineStart.UNDISPATCHED) { shots.load("f1", thumbnail, client) }
        first.cancel()
        again.cancel()
        first.join()
        again.join()
        assertFalse("both rows went", shots.failed("f1", thumbnail))
        assertNull(shots.image("f1", thumbnail))

        reply.complete(Unit)
        shots.load("f1", thumbnail, client)
        assertNotNull("the next row's", shots.image("f1", thumbnail))
        assertEquals(2, fetched)

        for ((id, decoding) in listOf("f2" to true, "f3" to false)) {
            reply = CompletableDeferred()
            decodes = decoding
            lateinit var starter: Job
            lateinit var late: Job
            whileDecoding = {
                late.cancel()
                starter.cancel()
            }
            starter = launch(start = CoroutineStart.UNDISPATCHED) { shots.load(id, thumbnail, client) }
            late = launch(start = CoroutineStart.UNDISPATCHED) { shots.load(id, thumbnail, client) }
            reply.complete(Unit)
            joinAll(starter, late)
            assertNull("$id kept for a row that went", shots.image(id, thumbnail))
            assertFalse("$id failed for a row that went", shots.failed(id, thumbnail))
        }
    }

    @Test
    fun testScreenshotsAreDecodedSmall() {
        val image = Bitmap.createBitmap(3000, 2000, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(255, 165, 0)) }
        val png = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val thumbnail = IconDecoder.decode(png, ScreenshotCache.Size.Thumbnail.pixels)!!
        assertEquals(listOf(240, 160), listOf(thumbnail.width, thumbnail.height))
        assertNull(IconDecoder.decode("not an image".toByteArray(), 240))
    }

    /** Only owners see these screens, so they may name Tailscale; the rest of the copy rules hold. */
    @Test
    fun testSharingCopyKeepsTheCopyRules() {
        val resources = ApplicationProvider.getApplicationContext<Context>().resources
        val labels = R.string::class.java.fields.filter { field -> listOf("sharing_", "people_", "person_", "feedback_inbox_").any { field.name.startsWith(it) } }
        assertTrue(labels.size > 50)
        for (field in labels) {
            val text = resources.getString(field.getInt(null))
            assertTrue("no em or en dashes: $text", !text.contains('—') && !text.contains('–'))
            assertTrue("a guest's device is a phone, and the host a computer: $text", !text.contains("iPhone") && !text.contains("machine"))
        }
    }

    /** Two devices of one person that joined the same day say the time too, on the phone's 12 or 24-hour clock. */
    @Test
    fun testSameDayDevicesShowTheTimeOnThePhonesClock() {
        val at = java.time.ZonedDateTime.of(2026, 10, 14, 15, 42, 0, 0, java.time.ZoneId.of("UTC"))
        assertEquals("Oct 14, 2026", joinedWhen(at, withTime = false, hours24 = true))
        assertEquals("Oct 14, 2026, 3:42\u00A0PM", joinedWhen(at, withTime = true, hours24 = false))
        assertEquals("Oct 14, 2026, 15:42", joinedWhen(at, withTime = true, hours24 = true))
    }
}
