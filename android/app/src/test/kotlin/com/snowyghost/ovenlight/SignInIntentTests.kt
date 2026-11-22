package com.snowyghost.ovenlight

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.URI
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private val signInPage = URI("https://login.tailscale.com/a/1a2b3c")

/** Under Robolectric, as RouterTests, for the router's clock. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class SignInIntentTests {
    private class Setup(scope: TestScope, state: NodeState = NodeState.Idle) {
        val ownerEnabled = MutableStateFlow(false)
        val ownerState = MutableStateFlow(state)
        val locked = MutableStateFlow(false)
        val router = Router()

        // As NodeManager.enableOwner: owner mode on now, the node's start a moment later.
        val intent = SignInIntent(scope.backgroundScope, ownerEnabled, ownerState, { ownerEnabled.value = true }, router, locked)
    }

    /** From the welcome screen or Set up my computer, the one tap leads to Tailscale's page once the node has its address, and only once. */
    @Test
    fun testOneTapOpensTheSignInOnceTheNodeHasItsAddress() = runTest {
        for (screen in listOf(null, RootSheet.SetUpComputer)) {
            val s = Setup(this)
            s.router.sheet.value = screen
            s.intent.begin()
            assertTrue(s.ownerEnabled.value)
            assertEquals(SignInIntent.Phase.AwaitingURL, s.intent.phase.value)
            s.ownerState.value = NodeState.Starting
            runCurrent()
            assertEquals(screen, s.router.sheet.value)
            s.ownerState.value = NodeState.NeedsLogin(signInPage)
            runCurrent()
            assertEquals(RootSheet.Login(signInPage), s.router.sheet.value)
            assertEquals(SignInIntent.Phase.Idle, s.intent.phase.value)
            // Back from the page without signing in, the launcher's Connect card is the way on: nothing opens again.
            s.router.sheet.value = null
            s.ownerState.value = NodeState.Starting
            runCurrent()
            s.ownerState.value = NodeState.NeedsLogin(URI("https://login.tailscale.com/a/4d5e6f"))
            runCurrent()
            assertNull(s.router.sheet.value)
        }
    }

    /** A node that fails, or turns out signed in already, ends the wait without opening anything. */
    @Test
    fun testTheWaitEndsWhenTheNodeFailsOrIsPastSigningIn() = runTest {
        for (end in listOf(NodeState.Failed("Couldn’t connect."), NodeState.AwaitingApproval, NodeState.Ready)) {
            val s = Setup(this)
            s.intent.begin()
            s.ownerState.value = NodeState.Starting
            runCurrent()
            s.ownerState.value = end
            runCurrent()
            assertEquals(SignInIntent.Phase.Idle, s.intent.phase.value)
            s.ownerState.value = NodeState.NeedsLogin(signInPage)
            runCurrent()
            assertNull("after $end", s.router.sheet.value)
        }
    }

    /** What the node said before owner mode went on, a failure or an old address, neither ends the wait nor opens. */
    @Test
    fun testWhatTheNodeSaidBeforeIsLeftBehind() = runTest {
        for (before in listOf(NodeState.Failed("Couldn’t connect."), NodeState.NeedsLogin(URI("https://login.tailscale.com/a/old")))) {
            val s = Setup(this, before)
            s.intent.begin()
            runCurrent()
            assertEquals(SignInIntent.Phase.AwaitingURL, s.intent.phase.value)
            assertNull(s.router.sheet.value)
            s.ownerState.value = NodeState.Starting
            s.ownerState.value = NodeState.NeedsLogin(signInPage)
            runCurrent()
            assertEquals(RootSheet.Login(signInPage), s.router.sheet.value)
        }
    }

    /**
     * Moving on before the address comes gives up: closing Set up my computer, opening another
     * screen or an app, taking owner mode back (the Connect card's way back), the lock, or leaving.
     */
    @Test
    fun testMovingOnGivesUp() = runTest {
        val app = WebApp(name = "Coach", startURL = URI("https://coach.example.com/"))
        val moves: List<Pair<String, (Setup) -> Unit>> = listOf(
            "closed Set up my computer" to { it.router.sheet.value = null },
            "opened Settings" to { it.router.sheet.value = RootSheet.Settings() },
            "opened an app" to { it.router.openApp.value = app },
            "took owner mode back" to { it.ownerEnabled.value = false },
            "locked" to { it.locked.value = true },
            "left Ovenlight" to { it.intent.giveUp() },
        )
        for ((move, act) in moves) {
            val s = Setup(this)
            s.router.sheet.value = RootSheet.SetUpComputer
            s.intent.begin()
            s.ownerState.value = NodeState.Starting
            runCurrent()
            act(s)
            runCurrent()
            assertEquals(move, SignInIntent.Phase.Idle, s.intent.phase.value)
            // A way back that turns owner mode on again, from Settings, still opens nothing.
            s.ownerEnabled.value = true
            s.locked.value = false
            s.ownerState.value = NodeState.NeedsLogin(signInPage)
            runCurrent()
            assertTrue(move, s.router.sheet.value !is RootSheet.Login)
        }
    }

    /** Owner mode turned on from Settings, with no intent begun, never opens the page by itself. */
    @Test
    fun testOwnerModeFromSettingsOpensNothing() = runTest {
        val s = Setup(this)
        val settings = RootSheet.Settings()
        s.router.sheet.value = settings
        s.ownerEnabled.value = true
        s.ownerState.value = NodeState.Starting
        runCurrent()
        s.ownerState.value = NodeState.NeedsLogin(signInPage)
        runCurrent()
        assertEquals(settings, s.router.sheet.value)
        assertEquals(SignInIntent.Phase.Idle, s.intent.phase.value)
    }
}
