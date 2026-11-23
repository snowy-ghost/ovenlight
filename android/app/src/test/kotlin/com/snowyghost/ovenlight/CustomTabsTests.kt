package com.snowyghost.ovenlight

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.URI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf

/** A phone with no browser at all, as Robolectric's starts (a plain view is all CustomTabs has), unless a test installs one. */
@RunWith(AndroidJUnit4::class)
class CustomTabsTests {
    private val context = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
    private val job = Job()
    private var away = false
    private val lifecycle = AppLifecycle(CoroutineScope(job), { 0L }, setAway = { away = it }, stopCapture = {}, closeNodes = {}, cameToFront = {})

    @After
    fun tearDown() = job.cancel()

    /** Opening Ovenlight's own tab begins an excursion, so the stop that follows isn't leaving; a tab that didn't open begins none. */
    @Test
    fun testATabThatOpensIsAnExcursion() {
        assertEquals(CustomTabs.Opened.Shown, CustomTabs.open(context, URI("https://ovenlight.app/privacy"), lifecycle))
        lifecycle.activityStopped()
        assertFalse("an excursion keeps things running", away)
        lifecycle.activityStarted()

        assertEquals(CustomTabs.Opened.Failed, CustomTabs.open(context, URI("https://ovenlight.app/join"), lifecycle))
        lifecycle.activityStopped()
        assertTrue("no tab, so stopping is leaving", away)
    }

    @Test
    fun testWithNoBrowserTheJoinPageNeverReachesOvenlight() {
        for (link in listOf("https://ovenlight.app/join#v=1", "https://OVENLIGHT.app/Join.html")) {
            assertEquals(link, CustomTabs.Opened.Failed, CustomTabs.open(context, URI(link), lifecycle))
            assertNull(link, shadowOf(context).nextStartedActivity)
        }
    }

    /**
     * A page's tab is ephemeral where the browser offers it, so a redirect there never finds
     * Ovenlight's Tailscale sign-in; the sign-in's and Machines page's own tabs keep it.
     */
    @Test
    fun testOnlyTheSignInsTabsShareTheBrowsersSession() {
        val browser = "com.example.browser"
        val packages = shadowOf(context.packageManager)
        val view = ComponentName(browser, "$browser.Main")
        packages.addActivityIfNotPresent(view)
        packages.addIntentFilterForActivity(
            view,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataScheme("https")
            },
        )
        val tabs = ComponentName(browser, "$browser.Tabs")
        packages.addServiceIfNotPresent(tabs)
        packages.addIntentFilterForService(
            tabs,
            IntentFilter("android.support.customtabs.action.CustomTabsService").apply { addCategory("androidx.browser.customtabs.category.EphemeralBrowsing") },
        )

        assertEquals(CustomTabs.Opened.Shown, CustomTabs.open(context, URI("https://example.com/"), lifecycle))
        val page = shadowOf(context).nextStartedActivity
        assertEquals(browser, page.`package`)
        assertTrue("a page's tab", page.getBooleanExtra(CustomTabsIntent.EXTRA_ENABLE_EPHEMERAL_BROWSING, false))
        assertTrue("in a task of its own, never under Ovenlight's card", page.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        // With no session from the browser yet, it opens without the keep-alive.
        assertEquals(CustomTabs.Opened.Shown, CustomTabs.open(context, URI("https://login.tailscale.com/a/abc"), lifecycle, keepAlive = true))
        val signIn = shadowOf(context).nextStartedActivity
        assertFalse("the sign-in's tab", signIn.getBooleanExtra(CustomTabsIntent.EXTRA_ENABLE_EPHEMERAL_BROWSING, false))
        assertEquals("in Ovenlight's task, which singleTask's return closes", 0, signIn.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    @Test
    fun testWithNoBrowserOtherPagesStillGo() {
        assertEquals(CustomTabs.Opened.Shown, CustomTabs.open(context, URI("https://ovenlight.app/support"), lifecycle))
        val started = shadowOf(context).nextStartedActivity
        assertEquals("https://ovenlight.app/support", started.dataString)
        assertNull("no browser to name", started.`package`)
    }
}
