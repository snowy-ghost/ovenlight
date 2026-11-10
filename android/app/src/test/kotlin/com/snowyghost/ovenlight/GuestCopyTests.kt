package com.snowyghost.ovenlight

import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class GuestCopyTests {
    @Test
    fun testEverythingAGuestCanSeeIsNeutral() {
        val copy = mutableListOf(
            ConnectionCopy.sharedBy("Riley"), ConnectionCopy.joinTitle(owner = "Riley", app = "Echo"),
            ConnectionCopy.joinDetail(owner = "Riley", app = "Echo", to = "Sam"), ConnectionCopy.joinDetail(owner = "Riley", app = "Echo", to = ""),
            ConnectionCopy.joining(owner = "Riley", app = "Echo"), ConnectionCopy.joiningDetail, ConnectionCopy.joined("Echo"),
            ConnectionCopy.noLongerSharedTitle, ConnectionCopy.noLongerShared(apps = listOf("Echo", "Notes"), owner = "Riley"),
            ConnectionCopy.joinWithInvite, ConnectionCopy.invitePrompt, ConnectionCopy.feedbackSent,
            ConnectionCopy.appAddress("echo.taildef456.ts.net"), ConnectionCopy.privateServer("hs.example.com", owner = "Riley"),
            ConnectionCopy.feedbackSentDetail(to = "Riley"), ConnectionCopy.feedbackSentDetail(to = null), ConnectionCopy.feedbackFailed,
            ConnectionCopy.feedbackTooMany, ConnectionCopy.feedbackNetwork, ConnectionCopy.feedbackOffline,
            ConnectionCopy.reportProblem, ConnectionCopy.leaveApps("Riley"), ConnectionCopy.leaveTitle("Riley"),
            ConnectionCopy.leaveDetail("Riley"), ConnectionCopy.removeSharedDetail("Riley"),
            AppAddress.signInFirst, AppAddress.notYourComputer,
            ConnectionCopy.connecting, ConnectionCopy.stopped, ConnectionCopy.couldNotStart, ConnectionCopy.stuck,
            ConnectionCopy.connecting(to = "Echo"), ConnectionCopy.cantReach("Echo"),
            ConnectionCopy.cantReachDetail(owner = null), ConnectionCopy.cantReachDetail(owner = "Riley"),
            ConnectionCopy.signIn(toOpen = "Echo"), ConnectionCopy.pageFailed, ConnectionCopy.offline, ConnectionCopy.offlineDetail,
            ConnectionCopy.notConnected, ConnectionCopy.notResponding("Echo", owner = "Riley"), ConnectionCopy.notResponding("Echo", owner = null),
            NodeState.Starting.summary(lockedOut = false), NodeMachine.next(NodeState.Ready, NodeEvent.Backend("Stopped", null)).summary(lockedOut = false),
            LauncherWelcome.title, LauncherWelcome.message, LauncherWelcome.noInvite, LauncherWelcome.share,
        )
        val report = MailDraft.problemReport(
            appName = "Echo", host = "echo.example.com", sharedBy = "Riley", connection = NodeState.Ready.summary(lockedOut = false),
            version = "1.0 (3)", android = "16", webView = "145.0.7632.218", model = "Google Pixel 9",
        )
        copy += listOf(report.subject, report.body)
        // All but LockedOut, whose words name the Tailnet Lock that keeps the phone out (testAJoinOnALockedOutNodeSaysWhoMustSignIt).
        copy += (JoinError.entries - JoinError.LockedOut).flatMap { listOf(it.title(owner = "Riley", app = "Echo"), it.message(owner = "Riley", app = "Echo")) }
        for (text in copy) CopyRules.assertNeutral(text)
    }

    /** The owner's own app on a node Tailnet Lock keeps out says to sign this phone; an app someone shared keeps a guest's words, whose fix is the join's. */
    @Test
    fun testTheOwnersCantReachOnALockedOutNodeSaysToSignIt() {
        val own = WebApp(name = "Notes", startURL = URI("https://notes.tailabc123.ts.net/"))
        val shared = own.copy(membershipID = "m1", sharedBy = "Riley")
        assertEquals(
            "Your Tailscale network uses Tailnet Lock, so this phone can’t reach your apps until you sign it. Find it marked Locked out on the Machines page and sign it from one of your signing devices, then try again.",
            ConnectionCopy.cantReachDetail(own, lockedOut = true),
        )
        assertEquals("Your computer may be asleep or offline. Wake it, or run ovenlight doctor on it, then try again.", ConnectionCopy.cantReachDetail(own, lockedOut = false))
        assertEquals(ConnectionCopy.cantReachDetail(owner = "Riley"), ConnectionCopy.cantReachDetail(shared, lockedOut = true))
        assertEquals("off the account, signing can't help", ConnectionCopy.cantReachDetail(own, refused = true), ConnectionCopy.cantReachDetail(own, refused = true, lockedOut = true))
    }

    /** The trial's words, exact, and never "computer" or Snowy Ghost. */
    @Test
    fun testTheTrialWordsAreExact() {
        assertEquals("Join your trial server?", TrialWords.joinTitle)
        assertEquals("It’s yours for 7 days.", TrialWords.joinDetail)
        assertEquals("Riley shared Notes with you. It runs on a 7-day trial server.", TrialWords.friendDetail(owner = "Riley", app = "Notes"))
        assertEquals("Trial holder shared Notes with you. It runs on a 7-day trial server.", TrialWords.friendDetail(owner = "Trial holder", app = "Notes"))
        for (text in listOf(TrialWords.joinTitle, TrialWords.joinDetail, TrialWords.friendDetail(owner = "Riley", app = "Notes"))) {
            CopyRules.assertNeutral(text)
            assertFalse(text, text.lowercase().contains("computer"))
            assertFalse(text, text.lowercase().contains("snowy ghost"))
        }
    }

    /** Android only: the owner's own apps say what to do about them; an app someone shared keeps a guest's words. */
    @Test
    fun testTheOwnersOwnAppsSayWhatToDo() {
        val own = WebApp(name = "Notes", startURL = URI("https://notes.tailabc123.ts.net/"))
        val shared = own.copy(membershipID = "m1", sharedBy = "Riley")
        assertEquals("Your computer may be asleep or offline. Wake it, or run ovenlight doctor on it, then try again.", ConnectionCopy.cantReachDetail(own))
        assertEquals("Notes isn’t on the account you’re signed in to. Sign in with the account it’s on, or remove it.", ConnectionCopy.cantReachDetail(own, refused = true))
        assertEquals("Notes isn’t running on your computer. Run ovenlight doctor there, then try again.", ConnectionCopy.notResponding(own))
        assertEquals(ConnectionCopy.cantReachDetail(owner = "Riley"), ConnectionCopy.cantReachDetail(shared, refused = true))
        assertEquals("Notes isn’t responding on Riley’s computer right now. Try again in a moment, or let Riley know.", ConnectionCopy.notResponding(shared))
    }
}
