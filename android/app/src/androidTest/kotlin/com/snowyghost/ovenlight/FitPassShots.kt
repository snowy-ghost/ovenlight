package com.snowyghost.ovenlight

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.platform.app.InstrumentationRegistry.getArguments
import java.io.File
import java.net.URI
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The fit pass's screens, whole screen with system bars, as `fit/<name>-<look>.png` in the app's
 * external files folder, in the look the `look` argument names: light (the default), dark or largest.
 * Captures for a design read, not checks: each passes once its picture is taken.
 */
@RunWith(AndroidJUnit4::class)
class FitPassShots {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun shot(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        // As a person's finger leaves it: no focus rings or tooltips, which keys and TalkBack bring.
        instrumentation.setInTouchMode(true)
        composeRule.waitForIdle()
        instrumentation.waitForIdleSync()
        Thread.sleep(900)
        val image = instrumentation.uiAutomation.takeScreenshot() ?: throw AssertionError("no screenshot for $name")
        val folder = File(instrumentation.targetContext.getExternalFilesDir(null), "fit").apply { mkdirs() }
        File(folder, "$name-$suffix.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun show(content: @Composable () -> Unit) {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        onMain {
            val style = if (look.dark) SystemBarStyle.dark(AndroidColor.TRANSPARENT) else SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
            composeRule.activity.enableEdgeToEdge(style, style)
        }
        composeRule.setContent { Looked(look, content) }
        composeRule.waitForIdle()
    }

    /** [content] as the app page shows a cover, with the content color it gives one (`AppHostView`). */
    private fun showCover(content: @Composable () -> Unit) = show {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface, content = content)
    }

    private val look = when (getArguments().getString("look")) { "dark" -> Look.Dark; "largest" -> Look.LargeText; else -> Look.Light }
    private val suffix = when (look) { Look.Dark -> "default-dark"; Look.LargeText -> "largest-light"; Look.Light -> "default-light" }

    private val recipes = WebApp(name = "Recipe Box", startURL = URI("https://recipe-box.tail1.ts.net/"), discovered = true)
    private val book = AdminApp("book-club", "Book Club", "https://book-club.tail1.ts.net/", online = true, shareable = true, guests = 2)
    private val machine = OwnerSharing.Machine(
        adminHost = "book-club.tail1.ts.net",
        apps = listOf(book, AdminApp("budget", "Budget", "https://budget.tail1.ts.net/", online = false)),
        guests = AdminGuestList(
            guests = listOf(
                AdminGuest("n1", "p1", "Sam", "book-club", claimedAt = Instant.ofEpochSecond(1_780_000_000), lastOpened = Instant.ofEpochSecond(1_784_000_000)),
                AdminGuest("n4", "p1", "Sam", "book-club", claimedAt = Instant.ofEpochSecond(1_784_000_000), lastOpened = Instant.now()),
                AdminGuest("n2", "p2", "Kim", "book-club", claimedAt = Instant.ofEpochSecond(1_786_000_000)),
            ),
            invites = listOf(AdminInvite("i3", "Lee", "p3", "book-club", AdminInvite.sent, expires = Instant.now().plusSeconds(86_400))),
            openedSince = Instant.ofEpochSecond(1_770_000_000),
            taggedDevices = AdminTaggedDevices(apps = 1, guests = 3, tailnet = 5),
            can = setOf("group", "move"),
        ),
        feedback = listOf(AdminFeedback("f1", Instant.now().minusSeconds(1_800), "book-club", "Sam", "guest", note = "The chapter list stops scrolling.")),
    )
    private val sharing = SharingState(MutableStateFlow(listOf(machine)))

    @Composable
    private fun Sharing(root: SharingPage) = SharingScreen(sharing, SharingPlace(root), onClose = {}, scope = rememberCoroutineScope())

    @Test
    fun testSharing() {
        show { Sharing(SharingPage.List) }
        shot("sharing-list")
    }

    @Test
    fun testSharingApp() {
        show { Sharing(SharingPage.App(machine.id, "book-club")) }
        shot("sharing-app-book-club")
    }

    @Test
    fun testPeople() {
        show { Sharing(SharingPage.People) }
        shot("people-list")
    }

    @Test
    fun testPerson() {
        show { Sharing(SharingPage.Person(machine.id, "p1")) }
        shot("person-sam")
    }

    @Test
    fun testMoveDevice() {
        show { Sharing(SharingPage.Person(machine.id, "p1")) }
        composeRule.onAllNodesWithContentDescription("Joined", substring = true).onFirst().performClick()
        composeRule.onNodeWithText(SharingCopy.thisIsSomeoneElse).performClick()
        shot("move-device-sheet")
    }

    @Test
    fun testFeedbackInbox() {
        show { Sharing(SharingPage.Feedback()) }
        shot("feedback-inbox")
    }

    @Test
    fun testInviteComposer() {
        show { InviteComposerDialog(InviteComposer(machine, book), sharing, rememberCoroutineScope(), onDismiss = {}) }
        Espresso.closeSoftKeyboard()
        shot("invite-composer")
        composeRule.onNode(hasSetTextAction()).performClick()
        Thread.sleep(1_500)
        shot("invite-composer-keyboard")
    }

    @Test
    fun testInviteResult() {
        show {
            val composer = InviteComposer(machine, book).apply {
                result = AdminShareResult(
                    AdminInvite("i9", "Jo", "p9", "book-club", AdminInvite.sent, expires = Instant.now().plusSeconds(7 * 86_400)),
                    link = "https://ovenlight.app/join#v=1&key=tskey-auth-k1&owner=Dimitri&app=book-club&invite=i9&host=book-club.tail1.ts.net&to=Jo",
                )
            }
            InviteComposerDialog(composer, sharing, rememberCoroutineScope(), onDismiss = {})
        }
        shot("invite-result")
    }

    private val owner = OwnerSettings(NodeState.Ready, TailnetStatus.User("jordan@example.com", "Jordan"), "example.com", deviceName = "pixel-9")

    @Test
    fun testSettingsOwner() {
        show { SettingsScreen(SettingsState(version = "1.1.0", build = 40, owner = owner), onClose = {}) }
        shot("settings-owner")
        composeRule.onNodeWithText("Acknowledgements").performScrollTo()
        shot("settings-owner-end")
    }

    @Composable
    private fun YourComputers(owner: OwnerSettings) =
        SettingsScreen(SettingsState(owner = owner), onClose = {}, pages = remember { mutableStateListOf(SettingsPage.List, SettingsPage.Computers) })

    @Test
    fun testYourComputers() {
        show { YourComputers(owner) }
        shot("your-computers")
    }

    @Test
    fun testYourComputersAwaitingApproval() {
        show { YourComputers(owner.copy(state = NodeState.AwaitingApproval, tailnet = null)) }
        shot("your-computers-approval")
    }

    @Test
    fun testYourComputersFailed() {
        show { YourComputers(owner.copy(state = NodeState.Failed(ConnectionCopy.stopped))) }
        shot("your-computers-failed")
    }

    private val riley = sharedOwner("m1", "Riley", "House Guide", "Pantry")
    private val three = listOf(riley, sharedOwner("m2", "Sam", "Book Club"), sharedOwner("m3", "Kim", joining = listOf("Garden Log" to null)))

    @Test
    fun testSettingsGuest() {
        show { SettingsScreen(SettingsState(shared = listOf(riley), version = "1.1.0", build = 40), onClose = {}) }
        shot("settings-guest")
    }

    @Test
    fun testSettingsGuestOfThree() {
        show { SettingsScreen(SettingsState(shared = three, version = "1.1.0", build = 40), onClose = {}) }
        shot("settings-guest-of-three")
    }

    @Test
    fun testSharedWithYou() {
        show { SettingsScreen(SettingsState(shared = three), onClose = {}, pages = remember { mutableStateListOf(SettingsPage.List, SettingsPage.Shared) }) }
        shot("shared-with-you")
    }

    @Test
    fun testSettingsBeforeSignIn() {
        show { SettingsScreen(SettingsState(version = "1.1.0", build = 40), onClose = {}) }
        shot("settings-before-sign-in")
    }

    /** A sign-in Tailscale took, before its netmap: connecting while it waits, Couldn’t connect past the mark. */
    @Test
    fun testSettingsLanded() {
        var pending by mutableStateOf(true)
        show { SettingsScreen(SettingsState(version = "1.1.0", build = 40, owner = OwnerSettings(NodeState.NeedsLogin(null), hasNoAccount = true, deviceName = "pixel-9", signInPending = pending)), onClose = {}) }
        shot("settings-landed-busy")
        pending = false
        shot("settings-landed-past-mark")
    }

    @Test
    fun testAddApp() {
        show { AddAppDialog(ownerSuffix = "tail1.ts.net", ownerState = NodeState.Ready, add = {}, present = {}, onClose = {}) }
        shot("add-app")
    }

    @Test
    fun testAddAppBeforeSignIn() {
        show { AddAppDialog(ownerSuffix = null, ownerState = NodeState.Idle, add = {}, present = {}, onClose = {}) }
        shot("add-app-before-sign-in")
    }

    @Test
    fun testSleepAlertSheet() {
        val apps = listOf(PilotLightStatus.AppCounts("recipes"))
        val mac = PilotLightComputer.Status(PilotLightStatus(active = true, computer = "Dimitri’s MacBook", sleepAlert = SleepAlert(on = true, quiet = QuietHours.NIGHT), checkedIn = Instant.now().minusSeconds(240), apps = apps, answered = Instant.now()))
        show {
            PilotLightScreen(
                PilotLightScreenState(active = true, boughtHere = true, willAutoRenew = true, computers = mapOf("riley-mac.tail1.ts.net" to mac), manage = {}, appsOn = { listOf("Recipe Box") }),
                onBack = {},
            )
        }
        composeRule.onNodeWithText(PilotLightCopy.SLEEP_ALERT).performScrollTo().performClick()
        Thread.sleep(3_000)
        shot("sleep-alert-sheet")
    }

    @Test
    fun testSendFeedback() {
        // A phone's page, the size the app's own snapshot is.
        val screenshot = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888).apply { eraseColor(AndroidColor.rgb(200, 120, 60)) }
        show { FeedbackSheet(recipes, FeedbackDraft(screenshot, URI("https://recipe-box.tail1.ts.net/soup")), density = 1f, send = { FeedbackResult.Sent }, onDismiss = {}, scope = rememberCoroutineScope()) }
        shot("send-feedback")
    }

    @Test
    fun testLockScreen() {
        show { LockScreen(isLocked = true, isAuthenticating = false, lastError = null, onUnlock = {}) }
        shot("lock-screen")
    }

    /** The unpublished notice as OvenlightApp's root draws a Notice, over the launcher it shows on, Recipe Box already gone from it. */
    @Test
    fun testUnpublishedNotice() {
        val notice = Notice.unpublished(listOf("Recipe Box"))
        val chores = WebApp(name = "Chores", startURL = URI("https://chores.tail1.ts.net/"), discovered = true)
        show {
            LauncherView(LauncherState(apps = listOf(chores), ownerEnabled = true, ownerState = NodeState.Ready))
            CoversPage()
            AlertDialog(
                onDismissRequest = {},
                title = { Text(notice.title) },
                text = { DialogText(notice.message) },
                confirmButton = { TextButton(onClick = {}) { Text("OK") } },
            )
        }
        shot("unpublished-notice")
    }

    private val ready = LauncherState(apps = listOf(recipes), ownerEnabled = true, ownerState = NodeState.Ready, signedInBefore = true, ownerLooked = true, deviceName = "pixel-9")

    @Test
    fun testLauncherCards() {
        var state by mutableStateOf(ready.copy(apps = emptyList(), ownerState = NodeState.Idle, signedInBefore = false))
        show { LauncherView(state) }
        shot("launcher-connect")
        state = ready.copy(apps = emptyList(), ownerState = NodeState.AwaitingApproval)
        shot("launcher-approve")
        state = ready.copy(apps = emptyList(), ownerStatus = TailnetStatus.decode(
            """{"BackendState":"Running","Health":["this node is locked out; it will not have connectivity until it is signed. For more info, see https://tailscale.com/s/locked-out"]}""",
        ))
        shot("launcher-locked-out")
        state = ready.copy(apps = emptyList(), ownerState = NodeState.Failed(ConnectionCopy.couldNotStart))
        shot("launcher-failed")
        state = ready.copy(apps = emptyList(), ownerState = NodeState.Failed(ConnectionCopy.stuck))
        shot("launcher-stuck")
    }

    /** The Connect card's button once Tailscale's page has closed on a sign-in it took. */
    @Test
    fun testLauncherConnectLanded() {
        show { LauncherView(ready.copy(apps = emptyList(), ownerState = NodeState.NeedsLogin(null), signedInBefore = false, ownerWasEnabled = true, signInStage = NodeManager.SignInStage.Starting)) }
        shot("launcher-connect-landed-busy")
    }

    /** The first-run screen, then Connect my computer's button once Tailscale's page has closed on a sign-in it took. */
    @Test
    fun testWelcome() {
        var state by mutableStateOf(LauncherState())
        show { LauncherView(state) }
        shot("welcome")
        state = LauncherState(ownerEnabled = true, ownerState = NodeState.NeedsLogin(null), signInStage = NodeManager.SignInStage.Starting)
        shot("welcome-landed-busy")
    }

    @Test
    fun testLauncherTiles() {
        val chores = WebApp(name = "Chores", startURL = URI("https://chores.tail1.ts.net/"), discovered = true)
        val shared = WebApp(name = "House Guide", startURL = URI("https://house-guide.tail2.ts.net/"), membershipID = "m1", sharedBy = "Riley")
        var state by mutableStateOf(ready.copy(apps = listOf(recipes, chores, shared), pilotLightCard = PilotLightCopy.cardWaited("Sam", 720, "Recipe Box")))
        show { LauncherView(state) }
        shot("launcher")
        state = state.copy(phoneOffline = true, offline = setOf(chores.id), copies = mapOf(recipes.id to Instant.now().minusSeconds(3_600)), pilotLightCard = null)
        shot("launcher-offline")
    }

    @Test
    fun testAppMenuConfirmations() {
        show { LauncherView(ready) }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for ((item, name) in listOf(R.string.launcher_rename to "rename", R.string.launcher_clear_data to "clear-data", R.string.launcher_remove_app to "remove")) {
            composeRule.onNodeWithText(recipes.name, useUnmergedTree = true).performTouchInput { longClick() }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(context.getString(item)).performClick()
            shot("confirm-$name")
            composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
            composeRule.waitForIdle()
        }
    }

    private val invite = InviteLink.parse(
        URI("https://ovenlight.app/join#v=1&control=https%3A%2F%2Fcontrolplane.tailscale.com&key=tskey-auth-k1&owner=Riley&app=echo-board&invite=i1&host=echo-board.taildef456.ts.net&name=Echo+Board&to=Sam"),
    )

    @Test
    fun testJoin() {
        var state by mutableStateOf(JoinState(canScan = true))
        var request by mutableStateOf(JoinRequest())
        show { JoinFlowScreen(request, state, onClose = {}) }
        shot("join-entry")
        request = JoinRequest(Result.success(invite))
        state = JoinState(phases = mapOf(JoinKey(invite) to JoinPhase.Joining))
        shot("join-progress")
        state = JoinState(phases = mapOf(JoinKey(invite) to JoinPhase.Failed(JoinError.Network)))
        shot("join-failed")
        state = JoinState(phases = mapOf(JoinKey(invite) to JoinPhase.Failed(JoinError.KeyRefused)))
        shot("join-refused")
    }

    /** With the camera not allowed (the test install grants nothing), the scanner says so. */
    @Test
    fun testScannerCameraRefused() {
        show { InviteScannerView(found = {}, cancel = {}) }
        shot("scanner-camera-refused")
    }

    @Test
    fun testLaunchPlaceholder() {
        showCover { LaunchPlaceholder(recipes, null) }
        shot("launch-placeholder")
        // A slow open: its spinner comes after a beat.
        composeRule.mainClock.advanceTimeBy(1_500)
        shot("launch-placeholder-slow")
    }

    @Test
    fun testNodeCardSignIn() {
        var action by mutableStateOf<NodeActionOverlay.Action>(NodeActionOverlay.Action.SignIn)
        var busy by mutableStateOf(false)
        showCover { Box(Modifier.fillMaxSize().background(LocalOvenColors.current.pageBackground)) { NodeActionCard(recipes, action, "pixel-9", {}, {}, {}, busy = busy) } }
        shot("node-card-sign-in")
        busy = true
        shot("node-card-sign-in-busy")
        // A sign-in Tailscale took shows the app's placeholder while it waits (launch-placeholder), and this past the mark.
        busy = false
        action = NodeActionOverlay.Action.Failed(ConnectionCopy.couldNotConnect)
        shot("node-card-landed-past-mark")
    }

    @Test
    fun testAppErrorPage() {
        showCover { LoadErrorView(R.drawable.ic_error, ConnectionCopy.offline, ConnectionCopy.offlineDetail, retry = {}, close = {}) }
        shot("app-error-offline")
    }

    @Test
    fun testFeedbackInboxEmpty() {
        val empty = SharingState(MutableStateFlow(listOf(machine.copy(feedback = emptyList()))))
        show { SharingScreen(empty, SharingPlace(SharingPage.Feedback()), onClose = {}, scope = rememberCoroutineScope()) }
        shot("feedback-inbox-empty")
    }

    @Test
    fun testSharingNotConnected() {
        var step by mutableStateOf<NotConnectedStep>(NotConnectedStep.TryAgain)
        show { SharingScreen(sharing.copy(isAvailable = false, notConnected = step), SharingPlace(SharingPage.List), onClose = {}, scope = rememberCoroutineScope()) }
        shot("sharing-not-connected")
        // A sign-in Tailscale took and still waiting; past the mark it is Try again, as above.
        step = NotConnectedStep.Busy
        shot("sharing-not-connected-landed-busy")
    }

    @Test
    fun testSetUp() {
        val signedIn = LauncherState(ownerEnabled = true, ownerState = NodeState.Ready, signedInBefore = true, ownerStatus = TailnetStatus.decode(status("Running", self = """"Self":{"HostName":"phone","UserID":1},""")))
        var state by mutableStateOf(signedIn)
        var noAccount by mutableStateOf(false)
        show { SetUpComputerScreen(state, hasNoAccount = noAccount, onClose = {}) }
        shot("setup")
        state = signedIn.copy(apps = listOf(recipes))
        shot("setup-arrived")
        // A sign-in Tailscale took, before its netmap: Connecting while it waits, Couldn’t connect with Reconnect past the mark.
        noAccount = true
        state = LauncherState(ownerEnabled = true, ownerState = NodeState.NeedsLogin(null), signInStage = NodeManager.SignInStage.Starting)
        shot("setup-landed-connecting")
        state = state.copy(signInStage = NodeManager.SignInStage.None)
        shot("setup-landed-past-mark")
    }

    @Test
    fun testShareSetUp() {
        show { ShareSetUpScreen("Recipe Box", "recipe-box", onClose = {}) }
        shot("share-setup")
    }

    private val plans = listOf(PilotLightPlan("monthly", "$4.99", "P1M", "P1M", "month-trial"), PilotLightPlan("yearly", "$39.99", "P1Y", "P1M", "year-trial"))

    @Test
    fun testPilotLight() {
        var subscribed by mutableStateOf(false)
        show {
            if (subscribed) PilotLightScreen(PilotLightScreenState(active = true, boughtHere = true, willAutoRenew = true, manage = {}), onBack = {})
            else PilotLightScreen(PilotLightScreenState(plans = plans), onBack = {})
        }
        shot("pilot-light-paid")
        subscribed = true
        shot("pilot-light-subscriber")
    }

    /** Request a refund: the row with no scroll, its confirm dialog, the support dialog, and the refunded dialog over the plans. */
    @Test
    fun testPilotLightRefund() {
        val mac = PilotLightComputer.Status(PilotLightStatus(active = true, computer = "Dimitri’s MacBook", sleepAlert = SleepAlert(on = true, quiet = QuietHours.NIGHT), checkedIn = Instant.now().minusSeconds(240), apps = listOf(PilotLightStatus.AppCounts("recipes")), answered = Instant.now()))
        var said = PilotLightCopy.REFUND_SUPPORT
        val subscriber = PilotLightScreenState(
            active = true, boughtHere = true, willAutoRenew = true, hasOrder = true, computers = mapOf("riley-mac.tail1.ts.net" to mac),
            manage = {}, appsOn = { listOf("Recipe Box") },
        )
        var state by mutableStateOf(subscriber)
        // What the store holds for the screen: the request's answer, until OK.
        var answer by mutableStateOf<String?>(null)
        show { PilotLightScreen(state.copy(refund = { answer = said }, refundSaid = answer, refundShown = { answer = null }), onBack = {}) }
        composeRule.onNodeWithText(PilotLightCopy.REFUND).assertIsDisplayed()
        shot("pilot-light-refund-row")
        composeRule.onNodeWithText(PilotLightCopy.REFUND).performClick()
        shot("pilot-light-refund-confirm")
        composeRule.onNodeWithText(PilotLightCopy.REFUND_YES).performClick()
        shot("pilot-light-refund-support")
        composeRule.onNodeWithText("OK").performClick()
        said = PilotLightCopy.REFUND_DONE
        composeRule.onNodeWithText(PilotLightCopy.REFUND).performClick()
        composeRule.onNodeWithText(PilotLightCopy.REFUND_YES).performClick()
        // The Mac still holds the purchase the refund ended, which raises no warning.
        val holding = PilotLightComputer.Status(mac.status.copy(active = false, refused = true, proof = "play:t1"))
        state = PilotLightScreenState(plans = plans, computers = mapOf("riley-mac.tail1.ts.net" to holding), appsOn = subscriber.appsOn, ended = setOf("play:t1"))
        shot("pilot-light-refund-done")
    }

    /** The paid screen's lines in place of, or beside, the plans. */
    @Test
    fun testPilotLightLines() {
        var state by mutableStateOf(PilotLightScreenState(plans = plans, pending = true))
        show { PilotLightScreen(state, onBack = {}) }
        shot("pilot-light-pending")
        state = PilotLightScreenState(plans = plans, onHold = true, boughtOnPlay = true)
        shot("pilot-light-on-hold")
        state = PilotLightScreenState(plansProblem = BillingProblem.Offline)
        shot("pilot-light-plans-problem")
        state = PilotLightScreenState(plansProblem = BillingProblem.NotSold)
        shot("pilot-light-not-sold")
        state = PilotLightScreenState(plans = plans, computers = mapOf("old-mac.tail1.ts.net" to PilotLightComputer.TooOld(updatesItself = true)), appsOn = { listOf("Recipe Box") })
        shot("pilot-light-too-old")
    }

    /** A subscriber's screen with a computer's offline alert row, then the Missed this week sheet its row opens. */
    @Test
    fun testPilotLightSubscriberAlerts() {
        val counts = PilotLightStatus.AppCounts("recipes", missing = 2, waits = listOf(PilotLightStatus.AppCounts.Wait("Sam", 300)))
        val mac = PilotLightStatus(active = true, computer = "Riley’s MacBook", sleepAlert = SleepAlert(on = true, quiet = QuietHours.NIGHT), checkedIn = Instant.now().minusSeconds(240), apps = listOf(counts), answered = Instant.now())
        show {
            PilotLightScreen(
                PilotLightScreenState(
                    active = true, boughtHere = true, willAutoRenew = true, computers = mapOf("riley-mac.tail1.ts.net" to PilotLightComputer.Status(mac)), manage = {},
                    appsOn = { listOf("Recipe Box") }, name = { _, _ -> "Recipe Box" },
                ),
                onBack = {},
            )
        }
        shot("pilot-light-subscriber-alerts")
        composeRule.onNodeWithText(PilotLightCopy.MISSED).performScrollTo().performClick()
        Thread.sleep(1_000)
        shot("pilot-light-subscriber-missed")
    }
}
