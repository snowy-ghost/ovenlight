package com.snowyghost.ovenlight

import java.net.URI
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppMenuPlanTests {
    private val t0: Instant = Instant.ofEpochSecond(1_790_000_000)

    private fun admin(shareable: Boolean) =
        AdminApp(slug = "coach", name = "Coach", url = "https://coach.tail1.ts.net/", online = true, shareable = shareable, guests = 0)

    private fun guest(name: String, app: String = "coach", removed: Boolean = false) = AdminGuest(
        deviceId = "n$name", person = "p$name", name = name, app = app, claimedAt = t0,
        removedAt = if (removed) t0 else null,
    )

    private fun invite(to: String, app: String = "coach") =
        AdminInvite(id = "i$to", to = to, person = "p$to", app = app, state = AdminInvite.sent, expires = t0)

    @Test
    fun testGroupsDevicesByPerson() {
        val pad = guest("Sam").copy(deviceId = "nPad")
        val sam = guest("Sam")
        val people = GuestPerson.all(listOf(sam, guest("Kim"), pad, guest("Sam", app = "notes"), guest("Lee", removed = true)))
        assertEquals(listOf("Sam", "Kim"), people.map { it.name })
        assertEquals("2 devices", people[0].devices)
        assertEquals("1 device", people[1].devices)
        assertEquals("pKim", people[1].id)
    }

    @Test
    fun testOwnerShareableAppCountsActiveGuestsOfThatApp() {
        val app = WebApp(name = "Coach", startURL = URI("https://coach.tail1.ts.net/"))
        val guests = AdminGuestList(guests = listOf(guest("Sam"), guest("Kim"), guest("Lee", removed = true), guest("Max", app = "notes")))
        val plan = AppMenuPlan.plan(app, admin(shareable = true) to guests, listOf(app))
        assertEquals(AppMenuPlan(share = AppMenuPlan.Share.Available, people = 2), plan)
        assertEquals("People (2)", AppMenuPlan.peopleTitle(2))
        assertEquals("People", AppMenuPlan.peopleTitle(0))
    }

    @Test
    fun testOwnerAppNotShareableOffersNoPeople() {
        val app = WebApp(name = "Coach", startURL = URI("https://coach.tail1.ts.net/"))
        val plan = AppMenuPlan.plan(app, admin(shareable = false) to AdminGuestList(guests = listOf(guest("Sam"))), listOf(app))
        assertEquals(AppMenuPlan(share = AppMenuPlan.Share.NotShareable), plan)
    }

    /**
     * Share stays in the menu, enabled, and opens the one command that starts sharing on its
     * computer, which asks there who the app is for.
     */
    @Test
    fun testAnAppThatIsntShareableNamesTheShareCommand() {
        val app = WebApp(name = "Budget", startURL = URI("https://budget.tail1.ts.net/"))
        assertEquals(AppMenuPlan.Share.NotShareable, AppMenuPlan.plan(app, admin(shareable = false) to AdminGuestList(), listOf(app)).share)
        assertEquals("Not shared yet. Set it up on your computer.", AppMenuPlan.notShareableDetail)
        assertEquals("ovenlight share budget", SharingList.shareCommand("budget"))
        CopyRules.assertNeutral(AppMenuPlan.notShareableDetail)
    }

    @Test
    fun testAppWithoutConnectorOffersNothing() {
        val app = WebApp(name = "Example", startURL = URI("https://example.com/"))
        assertEquals(AppMenuPlan(), AppMenuPlan.plan(app, admin = null, listOf(app)))
    }

    @Test
    fun testGuestNeverSeesShareOrPeople() {
        val app = WebApp(name = "Echo", startURL = URI("https://echo.tail5.ts.net/"), membershipID = "m1", sharedBy = "Riley")
        val notes = WebApp(name = "Notes", startURL = URI("https://notes.tail5.ts.net/"), membershipID = "m1", sharedBy = "Riley")
        val other = WebApp(name = "Pantry", startURL = URI("https://pantry.tail6.ts.net/"), membershipID = "m2", sharedBy = "Kim")
        // Even if the owner's view of a same-host app were at hand.
        val plan = AppMenuPlan.plan(app, admin(shareable = true) to AdminGuestList(), listOf(app, notes, other))
        assertEquals(AppMenuPlan(reportProblem = true, leaveOwner = "Riley"), plan)
        // Android only: with Riley's one app here, Leave would do just what Remove app does.
        assertEquals(AppMenuPlan(reportProblem = true), AppMenuPlan.plan(app, admin = null, listOf(app, other)))
    }

    /** A name a person already has can't go to a new one: Move waits, rather than asking for the screen lock and then being refused. The words are the invite composer's. */
    @Test
    fun testANewNameThatAPersonHasIsATakenName() {
        val list = AdminGuestList(guests = listOf(guest("Sam")), invites = listOf(invite("Kim", app = "notes")))
        assertEquals("Sam", GuestPerson.namesake(" sam ", list)?.name)
        assertEquals("Kim", GuestPerson.namesake("KIM", list)?.name)
        assertNull(GuestPerson.namesake("Sam L", list))
        val sam = GuestPerson.everyone(list)[0]
        assertEquals(
            "Sam is already in the list above. Choose them there, or use a name that tells them apart, like Sam L.",
            SharingCopy.namesakeWarning(sam, listed = true, place = "above"),
        )
        assertEquals(
            "Sam already has an invite. Use a name that tells them apart, like Sam L.",
            SharingCopy.namesakeWarning(sam, listed = false, place = "above"),
        )
    }

    /** A name that reads like one already there is its namesake, as the connector compares them: the phone's check can't pass what the connector refuses after the screen lock. */
    @Test
    fun testNamesakesAreFoundAsTheConnectorReadsNames() {
        val list = AdminGuestList(guests = listOf(guest("Sam \u014Cno"), guest("Kim")), invites = listOf(invite("Lee Park")))
        for (typed in listOf(
            "sam \u014Dno", "Sam\u200B \u014Cno", "Sam\uFE0F\u00A0\u3000\u014Cno", "Sam   O\u0304no", "Sam\u2800\u014Cno", "KI\u3164M",
            "  Lee\u2009Park ", "Kim\u034F",
        )) {
            assertNotNull(typed, GuestPerson.namesake(typed, list))
        }
        assertEquals("pSam \u014Cno", GuestPerson.namesake("Sam\u200B \u014Cno", list)?.id)
        for (typed in listOf("Sam", "Sam\u014Cno", "Kimm", "Lee")) assertNull(typed, GuestPerson.namesake(typed, list))
    }

    /**
     * The connector folds case with Go's `strings.EqualFold`, character by character, and the
     * phone's check says the same: it blocks no name the connector takes (Kotlin's `ignoreCase`
     * reads U+0130 and U+0131 as an i) and passes none it refuses (it folds UTF-16 units, so
     * it misses the Deseret capitals, which `EqualFold` folds).
     */
    @Test
    fun testNamesakesFoldCaseAsTheConnectorDoes() {
        val list = AdminGuestList(
            guests = listOf(guest("Stra\u00DFe"), guest("\u0130pek"), guest("\uD801\uDC1D"), guest("\u03A3\u03AF\u03C3\u03C5\u03C6\u03BF\u03C2"), guest("Sam"), guest("\u0131zmir")),
            invites = emptyList(),
        )
        for (typed in listOf("STRASSE", "i\u0307pek", "izmir", "Izmir", "\u0130zmir")) {
            assertNull("the connector takes $typed", GuestPerson.namesake(typed, list))
        }
        for (typed in listOf("\uD801\uDC45", "\u03C3\u03AF\u03C3\u03C5\u03C6\u03BF\u03C3", "sam", "stra\u00DFe", "\u0130PEK", "\u0130pek\u200B", "\u0131ZMIR")) {
            assertNotNull("the connector refuses $typed", GuestPerson.namesake(typed, list))
        }
    }

    /** With several computers, each is headed as Pilot Light names it, never by an app node's MagicDNS name. */
    @Test
    fun testAComputerIsHeadedByItsNameElseItsApps() {
        fun app(slug: String) = AdminApp(slug = slug, name = slug.replaceFirstChar { it.uppercase() }, url = "https://$slug.t.ts.net/", online = true, shareable = true, guests = 0)
        val machine = OwnerSharing.Machine(adminHost = "coach.t.ts.net", apps = listOf(app("coach"), app("notes")))
        fun status(computer: String?) = PilotLightComputer.Status(PilotLightStatus(computer = computer))
        assertEquals("Riley\u2019s Mac", machine.title(mapOf("coach.t.ts.net" to status("Riley\u2019s Mac"))))
        assertEquals("The computer with Coach and Notes", machine.title(mapOf("coach.t.ts.net" to status(null))))
        assertEquals("The computer with Coach and Notes", machine.title(mapOf("coach.t.ts.net" to PilotLightComputer.TooOld(updatesItself = false))))
        assertEquals("The computer with Coach and Notes", machine.title(emptyMap()))
    }

    /** Removing a reviewer cancels the review invite too, and says what that means. */
    @Test
    fun testRemovingAReviewerSaysTheReviewNeedsTheInvite() {
        assertEquals(" Their unused invites are canceled too.", SharingCopy.invitesCanceled(review = false))
        assertTrue(SharingCopy.invitesCanceled(review = true).endsWith(" " + SharingCopy.cancelReview))
        // Removing someone from one app cancels their open invites for it, as from every app.
        val list = AdminGuestList(invites = listOf(invite("p").copy(person = "p", review = true)))
        // From one app, the line names it: their invites to other apps stay.
        assertEquals(" Their unused invites to Coach are canceled too. " + SharingCopy.cancelReview, SharingCopy.invitesCanceled(list, person = "p", app = "coach", appName = "Coach"))
        assertEquals(SharingCopy.invitesCanceled(review = true), SharingCopy.invitesCanceled(list, person = "p"))
        assertEquals("no invite for Notes", "", SharingCopy.invitesCanceled(list, person = "p", app = "notes", appName = "Notes"))
        assertEquals("", SharingCopy.invitesCanceled(list, person = "q"))
    }

    @Test
    fun testInviteChoicesLeaveOutAppReview() {
        val review = invite("App Review").copy(review = true)
        val list = AdminGuestList(guests = listOf(guest("Sam")), invites = listOf(invite("Kim", app = "notes"), review))
        assertEquals(listOf("Sam", "Kim"), GuestPerson.invitable(list).map { it.name })
        assertEquals("still a name taken", listOf("Sam", "Kim", "App Review"), GuestPerson.everyone(list).map { it.name })
    }
}
