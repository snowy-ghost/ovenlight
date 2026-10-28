package com.snowyghost.ovenlight

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Pilot Light's screen in each state its offer has: Manage subscription only for a purchase on
 * this phone's Play account, since it opens Play's page, and no offer while Pilot Light is on.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w411dp-h891dp")
// Real drawing, which the icons need.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PilotLightScreenTests {
    @get:Rule
    val composeRule = createComposeRule()

    private val look = mutableStateOf(Look.Light)
    private val yearly = PilotLightPlan("yearly", "$39.99", "P1Y", "P1M", "year-trial")
    private val monthly = PilotLightPlan("monthly", "$4.99", "P1M", null, "month")

    private fun show(state: PilotLightScreenState) = composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }

    private fun assertShows(vararg texts: String) = texts.forEach { composeRule.onNodeWithText(it).performScrollTo().assertIsDisplayed() }

    private fun assertLacks(vararg texts: String) = texts.forEach { composeRule.onNodeWithText(it).assertDoesNotExist() }

    private fun inEveryLook(check: () -> Unit) = composeRule.inEveryLook(look) { check(); composeRule.checkAccessibility() }

    /**
     * The line for the owner's agent asks for notifications only while Pilot Light is off and
     * nothing says the app sends them already: once it's on, the relay refuses nothing.
     */
    @Test
    fun testTheAgentLineIsOfferedOnlyWithoutPilotLight() {
        val apps = listOf(PilotLightStatus.AppCounts("book-club"), PilotLightStatus.AppCounts("recipes", refused = 2))
        val computers = mapOf("book-club.tail1.ts.net" to PilotLightComputer.Status(PilotLightStatus(apps = apps)))
        var active by mutableStateOf(false)
        composeRule.setContent { Looked(look.value) { PilotLightScreen(PilotLightScreenState(active = active, boughtHere = true, plans = listOf(yearly), computers = computers), onBack = {}) } }
        assertShows(PilotLightCopy.COPY_LINE)
        composeRule.onAllNodesWithText(PilotLightCopy.COPY_LINE).assertCountEquals(1)
        active = true
        assertLacks(PilotLightCopy.COPY_LINE)
    }

    /** Back from Play's page, where a cancel turns renewal off, the screen asks Play again; opening it already did. */
    @Test
    fun testComingBackToTheScreenAsksPlayAgain() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle get() = registry
        }
        var restored = 0
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                Looked(look.value) { PilotLightScreen(PilotLightScreenState(active = true, boughtHere = true, restore = { restored++ }), onBack = {}) }
            }
        }
        composeRule.runOnIdle { assertEquals(0, restored) }
        composeRule.runOnIdle {
            owner.registry.currentState = Lifecycle.State.STARTED
            owner.registry.currentState = Lifecycle.State.RESUMED
        }
        composeRule.runOnIdle { assertEquals(1, restored) }
    }

    @Test
    fun testAPlayPurchaseHereCanBeManaged() {
        var managed = 0
        show(PilotLightScreenState(active = true, boughtHere = true, plans = listOf(yearly, monthly), manage = { managed++ }))
        inEveryLook {
            assertShows("Pilot Light is on.", PilotLightCopy.MANAGE)
            assertLacks(PilotLightCopy.MANAGED_ELSEWHERE, PilotLightCopy.TRY_FREE, PilotLightCopy.SUBSCRIBE, "Yearly")
        }
        composeRule.onNodeWithText(PilotLightCopy.MANAGE).performScrollTo().performClick()
        assertEquals(1, managed)
    }

    /** A phone that bought on Play here keeps Manage subscription while Play no longer returns the purchase, on account hold, beside the plans. */
    @Test
    fun testManageShowsForAPhoneThatBoughtHere() {
        var managed = 0
        show(PilotLightScreenState(boughtOnPlay = true, plans = listOf(yearly, monthly), manage = { managed++ }))
        inEveryLook {
            assertShows("Yearly", PilotLightCopy.MANAGE)
            assertLacks(PilotLightCopy.ON, PilotLightCopy.MANAGED_ELSEWHERE, PilotLightCopy.TELL_US)
        }
        composeRule.onNodeWithText(PilotLightCopy.MANAGE).performScrollTo().performClick()
        assertEquals(1, managed)
    }

    /** On through another store's purchase on one of the owner's computers: no offer, and no Manage, which would open Play's page. */
    @Test
    fun testAnotherStoresPurchaseIsOnWithNoManage() {
        show(PilotLightScreenState(active = true, boughtHere = false, plans = listOf(yearly, monthly)))
        inEveryLook {
            assertShows(PilotLightCopy.ON, PilotLightCopy.MANAGED_ELSEWHERE)
            assertLacks(PilotLightCopy.MANAGE, PilotLightCopy.TRY_FREE, PilotLightCopy.SUBSCRIBE, "Yearly")
        }
    }

    /** Until this opening has read Play and every computer, nothing is offered and nothing says it's on. */
    @Test
    fun testNothingIsOfferedBeforeTheComputersAreRead() {
        show(PilotLightScreenState(ready = false, plans = listOf(yearly, monthly)))
        inEveryLook {
            assertShows(PilotLightCopy.HEADLINE, PilotLightCopy.RESTORE)
            assertLacks("Yearly", PilotLightCopy.TRY_FREE, PilotLightCopy.SUBSCRIBE, PilotLightCopy.ON, PilotLightCopy.MANAGED_ELSEWHERE)
        }
    }

    /** Play out of reach says so, with Try again; only a phone whose Play can't take payments hears it's unavailable. */
    @Test
    fun testPlansPlayCouldNotGiveSayWhy() {
        var retried = 0
        val state = mutableStateOf(PilotLightScreenState(plansProblem = BillingProblem.Offline, retry = { retried++ }))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state.value, onBack = {}) } }
        inEveryLook {
            assertShows(BillingProblem.Offline.message, "Try again")
            assertLacks(PilotLightCopy.UNAVAILABLE)
        }
        composeRule.onNodeWithText("Try again").performScrollTo().performClick()
        assertEquals(1, retried)
        state.value = state.value.copy(plansProblem = BillingProblem.Unavailable)
        assertShows(PilotLightCopy.UNAVAILABLE)
        assertLacks(BillingProblem.Offline.message, "Try again")
    }

    /**
     * Pilot Light on while Android blocks Ovenlight's notifications: one line says so, with the
     * way to its settings, and goes as they come back on. Each app's menu switch reads off
     * meanwhile (testAlertsFollowTheMenuAndAndroid).
     */
    @Test
    fun testBlockedNotificationsAreNamedWhilePilotLightIsOn() {
        var opened = 0
        val state = mutableStateOf(PilotLightScreenState(active = true, boughtHere = true, notificationsOff = true, openNotificationSettings = { opened++ }))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state.value, onBack = {}) } }
        inEveryLook { assertShows(PilotLightCopy.NOTIFICATIONS_OFF, "Open settings") }
        assertEquals(
            "lined up with the screen's other text buttons",
            composeRule.onNodeWithText(PilotLightCopy.RESTORE).performScrollTo().getBoundsInRoot().left,
            composeRule.onNodeWithText("Open settings").performScrollTo().getBoundsInRoot().left,
        )
        composeRule.onNodeWithText("Open settings").performScrollTo().performClick()
        assertEquals(1, opened)
        state.value = state.value.copy(notificationsOff = false)
        assertLacks(PilotLightCopy.NOTIFICATIONS_OFF, "Open settings")
        state.value = PilotLightScreenState(notificationsOff = true, plans = listOf(yearly, monthly))
        assertLacks(PilotLightCopy.NOTIFICATIONS_OFF, "Open settings")
    }

    @Test
    fun testWithoutPilotLightThePlansAreOffered() {
        val bought = mutableListOf<PilotLightPlan>()
        show(PilotLightScreenState(plans = listOf(yearly, monthly), buy = { plan, _ -> bought += plan }))
        inEveryLook {
            assertShows("Yearly", PilotLightCopy.terms(yearly), "Monthly", PilotLightCopy.terms(monthly), PilotLightCopy.TRY_FREE, PilotLightCopy.RESTORE)
            assertLacks(PilotLightCopy.ON, PilotLightCopy.MANAGE, PilotLightCopy.MANAGED_ELSEWHERE)
        }
        composeRule.onNodeWithText("Monthly").performScrollTo().performClick()
        composeRule.onNodeWithText(PilotLightCopy.SUBSCRIBE).performScrollTo().performClick()
        assertEquals(listOf(monthly), bought)
    }
}
