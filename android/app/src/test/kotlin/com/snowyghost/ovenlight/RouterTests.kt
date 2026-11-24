package com.snowyghost.ovenlight

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.URI
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The invite in the connector's encoding, as InviteLinkTests has it. */
private const val connectorLink = "ovenlight://join?app=echo-board&control=https%3A%2F%2Fcontrolplane.tailscale.com&host=echo-board.taildef456.ts.net" +
    "&invite=3f9a1c2b7e&key=tskey-auth-kX1abc-DEF%2Bghi&name=Echo+Board&owner=Riley&to=Sam+Lee&v=1"

/** The same invite as the App Link the connector sends: the fields in the fragment. */
private val universalLink = connectorLink.replace("ovenlight://join?", "https://ovenlight.app/join#")

/** Under Robolectric for the phone's ICU, which orders and matches names as iOS does. */
@RunWith(AndroidJUnit4::class)
class RouterTests {
    private fun join(router: Router): JoinRequest? = (router.sheet.value as? RootSheet.Join)?.request

    @Test
    fun testInviteOpensTheJoinSheet() {
        val router = Router()
        router.handle(URI(universalLink))
        assertEquals("3f9a1c2b7e", join(router)?.invite?.getOrThrow()?.invite)
        // Another page on the site isn't an invite and opens nothing.
        router.sheet.value = null
        router.sheetDismissed()
        router.handle(URI("https://ovenlight.app/privacy"))
        assertNull(router.sheet.value)
    }

    /**
     * An app's Connect cover with owner mode off is Connect my computer's one tap: its sign-in
     * page opens over the app, which stays beneath, and over a sheet nothing opens by itself.
     */
    @Test
    fun testTheCoversConnectOpensTheSignInOverTheApp() {
        val router = Router()
        router.open(WebApp(name = "Coach", startURL = URI("https://coach.example.com/")))
        router.appAppeared()
        var signIns = 0
        connectFromCover(NodeState.Idle, ownerEnabled = false, router) { signIns++ }
        assertEquals(1, signIns)
        val page = URI("https://login.tailscale.com/a/1")
        assertTrue(router.offerSignInPage(page))
        assertEquals(RootSheet.Login(page, signIn = true), router.sheet.value)
        assertEquals("Coach", router.openApp.value?.name)
        // Owner mode on and waiting: the cover's tap opens the page the node asks for, with no second sign-in.
        router.sheet.value = null
        router.sheetDismissed()
        connectFromCover(NodeState.NeedsLogin(page), ownerEnabled = true, router) { signIns++ }
        assertEquals(1, signIns)
        assertEquals(RootSheet.Login(page), router.sheet.value)
        assertFalse("over a sheet the page waits for a tap", router.offerSignInPage(page))
        // The page went with no netmap yet: the tap waits on the node, with no page of its own.
        router.sheet.value = null
        router.sheetDismissed()
        connectFromCover(NodeState.NeedsLogin(null), ownerEnabled = true, router) { signIns++ }
        assertEquals(2, signIns)
        assertNull(router.sheet.value)
    }

    /**
     * A tab's page after the wait for the browser opens only while its sheet is still up, and a
     * sign-in page only while Connect my computer's attempt goes on: a Cancel meanwhile leaves it shut.
     */
    @Test
    fun testATabsPageAfterTheWaitOpensOnlyWhileStillWanted() {
        val router = Router()
        val page = RootSheet.Login(URI("https://login.tailscale.com/a/1"), signIn = true)
        router.present(page)
        assertTrue(router.stillWanted(page, signInPending = true))
        assertFalse("cancelled during the wait", router.stillWanted(page, signInPending = false))
        val asked = RootSheet.Login(URI("https://login.tailscale.com/a/1"))
        router.sheet.value = asked
        assertTrue("a page the person tapped for needs no attempt", router.stillWanted(asked, signInPending = false))
        router.sheet.value = RootSheet.Approve
        assertFalse("replaced meanwhile", router.stillWanted(page, signInPending = true))
    }

    /** iOS's twin waits for the closing cover; on Android the open app closes, then Join shows. */
    @Test
    fun testInviteOverAnOpenAppWaitsForItToClose() {
        val router = Router()
        router.open(WebApp(name = "Coach", startURL = URI("https://coach.example.com/")))
        router.appAppeared()
        router.handle(URI(connectorLink))
        assertNull(router.openApp.value)
        assertNull("a sheet can't show while the app is closing", router.sheet.value)
        router.appDismissed()
        assertEquals("3f9a1c2b7e", join(router)?.invite?.getOrThrow()?.invite)
    }

    /** A held link reads the list as it goes: an app removed while it waited would open as a blank page with no way out. */
    @Test
    fun testAHeldLinkForAnAppRemovedMeanwhileOpensNothing() {
        val notes = WebApp(name = "Notes", startURL = URI("https://notes.example.com/"))
        var listed = listOf(notes)
        val router = Router(apps = { listed }, opensByName = true)
        // As AppModel.handleLink holds it while Send feedback has a note.
        router.heldLink = { router.handle(URI("ovenlight://open?app=Notes")) }
        listed = emptyList()
        assertTrue(router.holdEnded())
        assertNull(router.openApp.value)
    }

    @Test
    fun testAHeldNotificationForAnAppRemovedMeanwhileOpensNothing() {
        val notes = WebApp(name = "Notes", startURL = URI("https://notes.example.com/"))
        var listed = listOf(notes)
        val router = Router(apps = { listed })
        router.heldLink = { router.openNotification(notes.host, null, null) }
        listed = emptyList()
        assertTrue(router.holdEnded())
        assertNull(router.openApp.value)
    }

    @Test
    fun testOpeningAnAppFromASheetWaitsForItToClose() {
        val prepared = mutableListOf<WebApp>()
        val router = Router(prepare = { prepared += it })
        val app = WebApp(name = "Coach", startURL = URI("https://coach.example.com/"))
        router.present(RootSheet.Settings())
        router.sheetAppeared()
        router.open(app)
        assertNull(router.sheet.value)
        assertNull(router.openApp.value)
        assertEquals("its page starts loading meanwhile", listOf(app), prepared)
        router.sheetDismissed()
        assertEquals(app.id, router.openApp.value?.id)
    }

    /** An app the registry no longer lists closes, open or opening behind a closing screen, and one still listed stays. */
    @Test
    fun testAnOpenAppRemovedFromTheListClosesItsCover() {
        val router = Router()
        val notes = WebApp(name = "Notes", startURL = URI("https://notes.example.com/"))
        val photos = WebApp(name = "Photos", startURL = URI("https://photos.example.com/"))
        router.open(notes)
        router.appAppeared()
        router.closeIfGone(listOf(photos))
        assertNull(router.openApp.value)
        router.appDismissed()

        router.open(notes)
        router.appAppeared()
        router.closeIfGone(listOf(notes, photos))
        assertEquals(notes.id, router.openApp.value?.id)
        router.openApp.value = null
        router.appDismissed()

        // One opening behind a closing sheet doesn't open once it's gone.
        router.present(RootSheet.Settings())
        router.sheetAppeared()
        router.open(notes)
        router.closeIfGone(listOf(photos))
        assertNull(router.openOrOpening)
        router.sheetDismissed()
        assertNull(router.openApp.value)
    }

    /**
     * Android only: a link to another app while a sign-in tab is over the open app swaps the
     * app at once, as with no tab up, and the tab closes. The iPhone's sign-in sheet is the open
     * app's own, never the router's.
     */
    @Test
    fun testALinkUnderASignInTabSwapsTheOpenApp() {
        val first = WebApp(name = "Coach", startURL = URI("https://coach.example.com/"))
        val second = WebApp(name = "Notes", startURL = URI("https://notes.example.com/"))
        val router = Router(apps = { listOf(first, second) }, opensByName = true)
        router.open(first)
        router.appAppeared()
        router.presentTab(RootSheet.Login(URI("https://login.tailscale.com/a/abc")))
        router.sheetAppeared()
        router.handle(URI("ovenlight://open?app=Notes"))
        assertEquals(second.id, router.openOrOpening?.id)
        assertNull("the tab closes", router.sheet.value)
        router.sheetDismissed()
        assertEquals(second.id, router.openApp.value?.id)
    }

    @Test
    fun testLinkedNamesMatchAsIOSMatchesThem() {
        assertTrue("composed either way", sameName("Caf\u00E9", "Cafe\u0301"))
        assertTrue(sameName("Stra\u00DFe", "STRASSE"))
        assertTrue(sameName("Coach", "coach"))
        assertFalse("a dotted capital I is its own letter", sameName("\u0130stanbul", "istanbul"))
        assertFalse("and so is a dotless i", sameName("\u0131stanbul", "Istanbul"))
        assertTrue(sameName("\u00DF", "\u1E9E"))
        assertTrue("full-width letters", sameName("\uFF43\uFF4F\uFF41\uFF43\uFF48", "coach"))
    }

    /** A link waits for discovery to list its app, not for the rest of the process. */
    @Test
    fun testALinkedAppNotListedStopsWaitingAfterDiscovery() {
        var now = 1_000_000L
        val router = Router(now = { now }, opensByName = true)
        val budget = WebApp(name = "Budget", startURL = URI("https://budget.example.com/"))
        router.handle(URI("ovenlight://open?app=Budget"))
        now += Router.LINK_WAIT_MILLIS
        router.appsChanged(listOf(budget))
        assertEquals("listed within the wait, it opens", budget.id, router.openApp.value?.id)

        router.openApp.value = null
        val notes = WebApp(name = "Notes", startURL = URI("https://notes.example.com/"))
        router.handle(URI("ovenlight://open?app=Notes"))
        now += Router.LINK_WAIT_MILLIS + 1
        router.appsChanged(listOf(budget))
        router.appsChanged(listOf(budget, notes))
        assertNull("listed later, it doesn't open over whatever is up", router.openApp.value)
    }

    @Test
    fun testALinkedAppWaitsForTheUnlock() {
        var locked = true
        val app = WebApp(name = "Coach", startURL = URI("https://coach.example.com/"))
        val router = Router(isLocked = { locked }, apps = { listOf(app) }, opensByName = true)
        router.handle(URI("ovenlight://open?app=coach"))
        assertNull("nothing opens under the lock screen", router.openApp.value)
        locked = false
        router.appsChanged(listOf(app))
        assertEquals(app.id, router.openApp.value?.id)
    }

    /** A later tap or link wins over an app tap waiting for the unlock: Pilot Light's screen or the join sheet stays up, and the app doesn't open. */
    @Test
    fun testALaterTapWinsOverAnEarlierAppTap() {
        var locked = true
        val app = WebApp(name = "Coach", startURL = URI("https://coach.example.com/"))
        val router = Router(isLocked = { locked }, apps = { listOf(app) }, now = { 0L })
        router.openNotification(app.host, "/today", null)
        router.openPilotLight()
        locked = false
        router.appsChanged(listOf(app))
        assertNull("the app doesn't open after Pilot Light's tap", router.openApp.value)
        assertEquals(SettingsPage.PilotLight, (router.sheet.value as? RootSheet.Settings)?.pages?.last())

        router.sheet.value = null
        router.sheetDismissed()
        locked = true
        router.openNotification(app.host, "/today", null)
        router.handle(URI(universalLink))
        locked = false
        router.appsChanged(listOf(app))
        assertNull("nor after an invite", router.openApp.value)
        assertTrue("the join sheet stays", join(router) != null)
    }

    /** Android only: a home screen shortcut opens its app by ID, which a rename doesn't change. */
    @Test
    fun testAShortcutOpensItsAppByID() {
        val app = WebApp(name = "Coach", startURL = URI("https://coach.example.com/"))
        val namedLikeIt = WebApp(name = app.id.toString(), startURL = URI("https://other.example.com/"))
        var listed = listOf(app, namedLikeIt)
        val router = Router(apps = { listed })
        router.handle(URI("ovenlight://open?id=${UUID.randomUUID()}"))
        assertNull("a removed app's shortcut opens nothing", router.openApp.value)
        listed = listOf(namedLikeIt, app.copy(name = "Renamed"))
        router.handle(URI("ovenlight://open?id=${app.id}"))
        assertEquals(app.id, router.openApp.value?.id)
    }

    /**
     * Android only: a release build opens no app by name, since any app or page could send the
     * link and a name is easy to guess. A shortcut's link by ID still opens its app.
     */
    @Test
    fun testOpeningAnAppByNameIsDebugOnly() {
        val app = WebApp(name = "Coach", startURL = URI("https://coach.example.com/"))
        val router = Router(apps = { listOf(app) }, opensByName = false)
        router.handle(URI("ovenlight://open?app=Coach"))
        assertNull("opened by name", router.openApp.value)
        router.handle(URI("ovenlight://open?id=${app.id}"))
        assertEquals(app.id, router.openApp.value?.id)
    }

    /** On a return from the background, a link arrives before the lock does. */
    @Test
    fun testALinkedAppWaitsWhileTheLockIsDue() {
        var now = 1_000_000L
        var saved = false
        val lock = LockManager(MemoryStore(), hasSavedData = { saved }, now = { now })
        lock.lockAfterSeconds = 60
        saved = true
        // Stands in for the fingerprint or screen lock, which a test can't pass; the rest is the app's own check.
        var unlocked = false
        val app = WebApp(name = "Coach", startURL = URI("https://coach.example.com/"))
        val router = Router(isLocked = { !unlocked && lock.holdsLinks }, apps = { listOf(app) }, opensByName = true)
        lock.didEnterBackground()
        now += 60_000
        router.handle(URI("ovenlight://open?app=coach"))
        assertNull("nothing loads before the lock screen covers it", router.openApp.value)
        lock.willBecomeActive()
        assertTrue(lock.isLocked.value)
        router.appsChanged(listOf(app))
        assertNull(router.openApp.value)
        unlocked = true
        router.appsChanged(listOf(app))
        assertEquals(app.id, router.openApp.value?.id)
    }

    @Test
    fun testANotificationsPageStaysOnItsApp() {
        val app = WebApp("Chores", URI("https://chores.example.ts.net/"))
        assertEquals("https://chores.example.ts.net/today?x=1#y", Router.page("/today?x=1#y", app))
        assertEquals("https://chores.example.ts.net/", Router.page("/", app))
        for (path in listOf(null, "", "today", "//evil.example/", "https://evil.example/", "/\\evil.example")) {
            assertNull(path ?: "null", Router.page(path, app))
        }
    }

    /**
     * A notification tapped while locked waits [Router.LINK_WAIT_MILLIS] from the tap, and only
     * while its app stays listed: once its app left the list, or the wait ran out, nothing opens
     * by itself. One held for Send feedback goes with its app too.
     */
    @Test
    fun testATapWhileLockedOpensNothingOnceItsAppLeftOrItsWaitRanOut() {
        var now = 1_000_000L
        var locked = true
        val pages = mutableListOf<String>()
        val notes = WebApp(name = "Notes", startURL = URI("https://notes.example.com/"))
        val router = Router(isLocked = { locked }, apps = { listOf(notes) }, openPage = { _, url, _ -> pages += url }, now = { now })
        router.openNotification(notes.host, "/today", "n1")
        router.closeIfGone(emptyList())
        router.appsChanged(emptyList())
        router.appsChanged(listOf(notes))
        locked = false
        router.appsChanged(listOf(notes))
        assertNull("its app left the list", router.openApp.value)

        locked = true
        router.openNotification(notes.host, "/today", "n1")
        now += Router.LINK_WAIT_MILLIS + 1
        locked = false
        router.appsChanged(listOf(notes))
        assertNull("the wait ran out under the lock", router.openApp.value)

        val held = router.notification(notes.host, "/today", "n1")
        router.appsChanged(emptyList())
        router.appsChanged(listOf(notes))
        held()
        assertNull("held, its app left the list", router.openApp.value)
        assertEquals(emptyList<String>(), pages)
    }

    /** Android only: a tap on an app's notification opens the app at its page, and one for an app not on this phone opens nothing. */
    @Test
    fun testANotificationOpensItsAppAtItsPage() {
        val opened = mutableListOf<Pair<String, String>>()
        val app = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val router = Router(apps = { listOf(app) }, openPage = { shown, url, _ -> opened += shown.name to url })
        router.openNotification("other.example.ts.net", "/today", "n1")
        assertNull(router.openApp.value)
        router.openNotification("Chores.Example.ts.net.", "/today", "n1")
        assertEquals(app.id, router.openApp.value?.id)
        assertEquals(listOf("Chores" to "https://chores.example.ts.net/today"), opened)
    }

    /** Android only: a notification tapped while WebView is still starting opens its app at its page once WebView is ready. */
    @Test
    fun testANotificationTappedBeforeWebViewIsReadyOpensItsPageOnceItIs() {
        var ready = false
        val opened = mutableListOf<Pair<String, String>>()
        val app = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val router = Router(apps = { listOf(app) }, webViewReady = { ready }, openPage = { shown, url, _ -> opened += shown.name to url })
        router.openNotification("chores.example.ts.net", "/today", "n1")
        assertNull(router.openApp.value)
        ready = true
        router.appsChanged(listOf(app))
        assertEquals(app.id, router.openApp.value?.id)
        assertEquals(listOf("Chores" to "https://chores.example.ts.net/today"), opened)
    }

    /**
     * Android only: a link that opens nothing (a release build's open by name, an open naming
     * no app) leaves a tapped notification waiting to open its app at its page.
     */
    @Test
    fun testALinkThatOpensNothingKeepsANotificationsPage() {
        var ready = false
        val opened = mutableListOf<Pair<String, String>>()
        val app = WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true)
        val router = Router(apps = { listOf(app) }, webViewReady = { ready }, openPage = { shown, url, _ -> opened += shown.name to url }, opensByName = false)
        router.openNotification("chores.example.ts.net", "/today", "n1")
        router.handle(URI("ovenlight://open?app=Chores"))
        router.handle(URI("ovenlight://open?page=1"))
        ready = true
        router.appsChanged(listOf(app))
        assertEquals(app.id, router.openApp.value?.id)
        assertEquals(listOf("Chores" to "https://chores.example.ts.net/today"), opened)
    }

    /**
     * Cancel, or any end, while the sign-in's page waits to open (for the browser, say) takes it
     * down, so it never opens after the welcome said it wouldn't. One already in its tab, and
     * another sheet, stay.
     */
    @Test
    fun testASignInsEndTakesDownItsPageNotYetOpen() {
        val router = Router()
        val page = RootSheet.Login(URI("https://login.tailscale.com/a/1a2b3c"), signIn = true)
        router.present(page)
        router.signInEnded(tabOpen = true)
        assertEquals("open in its tab, the tab's close takes it down", page, router.sheet.value)
        router.signInEnded(tabOpen = false)
        assertNull(router.sheet.value)
        for (other in listOf(RootSheet.Login(URI("https://login.tailscale.com/a/1a2b3c")), RootSheet.SetUpComputer)) {
            router.present(other)
            router.signInEnded(tabOpen = false)
            assertEquals(other, router.sheet.value)
            router.sheet.value = null
        }
    }
}
