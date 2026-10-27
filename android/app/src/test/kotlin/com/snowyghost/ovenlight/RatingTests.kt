package com.snowyghost.ovenlight

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** The rating prompt's moment, and Rate Ovenlight's way to Play. */
@RunWith(AndroidJUnit4::class)
class RatingTests {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Application>()

    /**
     * Only back on the launcher from an app that opened, once apps opened on three different days,
     * once a version, and never at the first launch.
     */
    @Test
    fun testTheRatingPromptWaitsForAMomentOfSuccess() {
        val place = RatingPrompt.Place.Launcher
        assertTrue(RatingPrompt.due(days = 3, version = "1.1.0", askedIn = null, firstLaunch = false, place = place))
        assertTrue("a new version may ask again", RatingPrompt.due(3, "1.1.0", askedIn = "1.0.3", firstLaunch = false, place = place))
        assertFalse("two days", RatingPrompt.due(2, "1.1.0", null, false, place))
        assertFalse("asked in this version", RatingPrompt.due(3, "1.1.0", "1.1.0", false, place))
        assertFalse("first launch", RatingPrompt.due(3, "1.1.0", null, true, place))
        assertFalse("over an error", RatingPrompt.due(3, "1.1.0", null, false, RatingPrompt.Place.OverAnError))
        assertFalse("on the welcome screen", RatingPrompt.due(3, "1.1.0", null, false, RatingPrompt.Place.Welcome))

        val store = MemoryStore()
        var today = 20_000L
        fun launch(version: String = "1.1.0") = RatingPrompt(store, version) { today }
        val first = launch()
        repeat(3) { first.appClosed(place) }
        today += 1
        first.appClosed(RatingPrompt.Place.OverAnError)
        assertEquals("a day counts back from an app that opened", 1, store.getInt(RatingPrompt.DAYS_KEY, 0))
        first.appClosed(place)
        today += 1
        first.appClosed(RatingPrompt.Place.Welcome)
        assertEquals("three different days", 3, store.getInt(RatingPrompt.DAYS_KEY, 0))
        assertFalse("never at the first launch", first.shown.value)

        val second = launch()
        second.appClosed(RatingPrompt.Place.OverAnError)
        assertFalse(second.shown.value)
        second.appClosed(place)
        assertTrue(second.shown.value)
        second.answered()
        assertFalse(second.shown.value)
        second.appClosed(place)
        assertFalse("once a version, whatever the answer", second.shown.value)
        assertFalse(launch().apply { appClosed(place) }.shown.value)
        assertTrue("the next version asks again", launch("1.2.0").apply { appClosed(place) }.shown.value)
    }

    /** Leaving an owner from inside one of their apps closes it without a rating question, even on a day it would ask. */
    @Test
    fun testLeavingAnOwnerAsksForNoRating() {
        val store = MemoryStore()
        store.putBoolean(RatingPrompt.LAUNCHED_KEY, true)
        store.putInt(RatingPrompt.DAYS_KEY, RatingPrompt.DAYS)
        val prompt = RatingPrompt(store, "1.1.0") { 20_000L }
        var closed = 0
        val exits = AppExits(close = { closed++ }, opened = { true }) { opened ->
            prompt.appClosed(if (opened) RatingPrompt.Place.Launcher else RatingPrompt.Place.OverAnError)
        }
        exits.leaving()
        assertEquals(1, closed)
        assertFalse(prompt.shown.value)
        assertNull("not spent on a leave", store.getString(RatingPrompt.ASKED_KEY))
        exits.home()
        assertEquals(2, closed)
        assertTrue("home from the same app asks", prompt.shown.value)
    }

    /** Either answer closes the question, and only one opens Play. Nothing asks how the person feels first. */
    @Test
    fun testTheRatingDialogOffersPlayOrNotNow() {
        var answers = 0
        composeRule.setContent { OvenlightTheme { RatingDialog(answered = { answers++ }) } }
        composeRule.onNodeWithText("Rate Ovenlight").assertIsDisplayed()
        composeRule.onNodeWithText("A rating on Google Play helps other people find Ovenlight.").assertIsDisplayed()
        composeRule.onNodeWithText("Not now").performClick()
        assertEquals(1, answers)
        assertNull(shadowOf(context).nextStartedActivity)
        composeRule.onNodeWithText("Rate Ovenlight on Google Play").performClick()
        assertEquals(2, answers)
        assertEquals(StorePage.MARKET, shadowOf(context).nextStartedActivity.dataString)
    }

    /** Play's own app where there is one, its web page where there isn't. */
    @Test
    fun testRateOvenlightOpensPlayOrItsWebPage() {
        assertTrue(StorePage.open(context))
        assertEquals("market://details?id=com.snowyghost.ovenlight", shadowOf(context).nextStartedActivity.dataString)

        shadowOf(context).checkActivities(true)
        val browser = ComponentName("com.example.browser", "com.example.browser.Browser")
        shadowOf(context.packageManager).apply {
            addActivityIfNotPresent(browser)
            addIntentFilterForActivity(
                browser,
                IntentFilter(Intent.ACTION_VIEW).apply {
                    addCategory(Intent.CATEGORY_DEFAULT)
                    addDataScheme("https")
                },
            )
        }
        assertTrue(StorePage.open(context))
        assertEquals("https://play.google.com/store/apps/details?id=com.snowyghost.ovenlight", shadowOf(context).nextStartedActivity.dataString)
    }
}
