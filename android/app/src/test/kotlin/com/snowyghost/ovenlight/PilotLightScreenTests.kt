package com.snowyghost.ovenlight

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    /** [text], scrolled to where it's in the scroll: the pinned offer has nothing to scroll. */
    private fun reach(text: String) = composeRule.onNodeWithText(text).apply {
        if (hasAnyAncestor(hasScrollAction()).matches(fetchSemanticsNode())) performScrollTo()
    }

    private fun assertShows(vararg texts: String) = texts.forEach { reach(it).assertIsDisplayed() }

    private fun assertLacks(vararg texts: String) = texts.forEach { composeRule.onNodeWithText(it).assertDoesNotExist() }

    private fun inEveryLook(check: () -> Unit) = composeRule.inEveryLook(look) { check(); composeRule.checkAccessibility() }

    /**
     * The line for the owner's agent asks for notifications only while Pilot Light is off and
     * nothing says the app sends them already: once it's on, the relay refuses nothing.
     */
    @Test
    fun testTheAgentLineIsOfferedOnlyWithoutPilotLight() {
        val apps = listOf(PilotLightStatus.AppCounts("book-club", missing = 1), PilotLightStatus.AppCounts("recipes", refused = 2))
        val computers = mapOf("book-club.tail1.ts.net" to PilotLightComputer.Status(PilotLightStatus(apps = apps)))
        var active by mutableStateOf(false)
        composeRule.setContent { Looked(look.value) { PilotLightScreen(PilotLightScreenState(active = active, boughtHere = true, plans = listOf(yearly), computers = computers), onBack = {}) } }
        assertShows(PilotLightCopy.COPY_LINE)
        composeRule.onAllNodesWithText(PilotLightCopy.COPY_LINE).assertCountEquals(1)
        composeRule.onNodeWithContentDescription("Copy a line for your agent about book-club").assertExists()
        // Held, so Copied is seen before the clock takes it back.
        composeRule.mainClock.autoAdvance = false
        reach(PilotLightCopy.COPY_LINE).performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText(PilotLightCopy.COPIED).assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        // Held for the two seconds, then back.
        composeRule.mainClock.advanceTimeBy(1_900)
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText(PilotLightCopy.COPIED).assertExists()
        composeRule.mainClock.advanceTimeBy(100)
        composeRule.mainClock.advanceTimeByFrame()
        assertShows(PilotLightCopy.COPY_LINE)
        assertLacks(PilotLightCopy.COPIED)
        // Going back is silent.
        composeRule.onNodeWithText(PilotLightCopy.COPY_LINE).assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
        composeRule.mainClock.autoAdvance = true
        active = true
        assertLacks(PilotLightCopy.COPY_LINE)
    }

    /**
     * The offer lists what Pilot Light does, then the computers and what they missed this week,
     * then the footnote and the plans.
     */
    @Test
    fun testThePitchAndWhatWasMissedComeBeforeThePlans() {
        val counts = mutableStateOf(PilotLightStatus.AppCounts("recipes", missing = 2))
        composeRule.setContent {
            Looked(look.value) {
                val computers = mapOf("recipes.tail1.ts.net" to PilotLightComputer.Status(PilotLightStatus(apps = listOf(counts.value))))
                PilotLightScreen(PilotLightScreenState(plans = listOf(yearly), computers = computers), onBack = {})
            }
        }
        inEveryLook { assertShows(*PilotLightCopy.pitch.flatMap { it.toList() }.toTypedArray(), PilotLightCopy.HEADLINE, PilotLightCopy.FOOTNOTE, PilotLightCopy.PHONES) }
        assertLacks(PilotLightCopy.HOW_IT_WORKS, *PilotLightCopy.howItWorks.toTypedArray())
        fun top(text: String) = composeRule.onNodeWithText(text).getUnclippedBoundsInRoot().top
        composeRule.onNodeWithText(PilotLightCopy.HEADLINE).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        assertTrue("the rows under the headline", top(PilotLightCopy.HEADLINE) < top(PilotLightCopy.pitch.first().first))
        assertTrue("missed counts after the rows", top(PilotLightCopy.pitch.last().second) < top("recipes"))
        assertTrue("the small print ends the scroll", top("recipes") < top(PilotLightCopy.FOOTNOTE) && top(PilotLightCopy.FOOTNOTE) < top(PilotLightCopy.PHONES))
        // The plans, Try it free and the line that it renews are pinned under the scroll, in that order.
        assertTrue(top("Yearly") < top(PilotLightCopy.TRY_FREE) && top(PilotLightCopy.TRY_FREE) < top(PilotLightCopy.RENEWS) && top(PilotLightCopy.RENEWS) < top(PilotLightCopy.RESTORE))
        counts.value = PilotLightStatus.AppCounts("recipes")
        composeRule.waitForIdle()
        assertTrue("nothing missed stays before the small print", top(PilotLightCopy.NOTHING_MISSED) < top(PilotLightCopy.FOOTNOTE))
    }

    /** A subscriber reads how it works in place of the pitch and its headline, which they already bought, by the same small print. */
    @Test
    fun testASubscriberSeesHowItWorksInPlaceOfThePitch() {
        composeRule.setContent { Looked(look.value) { PilotLightScreen(PilotLightScreenState(active = true, boughtHere = true, willAutoRenew = true), onBack = {}) } }
        inEveryLook {
            assertShows(PilotLightCopy.HOW_IT_WORKS, *PilotLightCopy.howItWorks.toTypedArray(), PilotLightCopy.FOOTNOTE, PilotLightCopy.PHONES)
            assertLacks(PilotLightCopy.HEADLINE, PilotLightCopy.RENEWS, *PilotLightCopy.pitch.flatMap { it.toList() }.toTypedArray())
        }
        composeRule.onNodeWithText(PilotLightCopy.HOW_IT_WORKS).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
    }

    /**
     * What was missed sits under one "Missed this week" heading, each count on its own line, with
     * no row for an app that missed nothing, with Pilot Light off or on, and no button in any row.
     * "Nothing missed." stands in for the rows when no app missed anything.
     */
    @Test
    fun testMissedThisWeekLeavesOutAppsThatMissedNothing() {
        val apps = mutableStateOf(listOf(PilotLightStatus.AppCounts("recipes", missing = 3, old = 1), PilotLightStatus.AppCounts("book-club")))
        val active = mutableStateOf(false)
        composeRule.setContent {
            Looked(look.value) {
                val computers = mapOf("recipes.tail1.ts.net" to PilotLightComputer.Status(PilotLightStatus(apps = apps.value)))
                PilotLightScreen(PilotLightScreenState(active = active.value, boughtHere = active.value, plans = listOf(yearly), computers = computers), onBack = {})
            }
        }
        fun top(matcher: SemanticsMatcher) = composeRule.onNode(matcher).getUnclippedBoundsInRoot().top
        for (on in listOf(false, true)) {
            active.value = on
            apps.value = listOf(PilotLightStatus.AppCounts("recipes", missing = 3, old = 1), PilotLightStatus.AppCounts("book-club"))
            inEveryLook {
                assertShows(PilotLightCopy.MISSED, "recipes", "Opened 3 times with no saved copy.", "Opened once with an old copy.")
                assertLacks("book-club", PilotLightCopy.NOTHING_MISSED)
            }
            composeRule.onNodeWithText(PilotLightCopy.MISSED).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            assertTrue(top(hasText(PilotLightCopy.MISSED)) < top(hasText("recipes")))
            assertTrue("each count on its own line", top(hasText("Opened 3 times with no saved copy.")) < top(hasText("Opened once with an old copy.")))
            // No button from the heading to what follows the list: the agent's block, or How it works while Pilot Light is on.
            val listEnd = top(hasText(if (on) PilotLightCopy.HOW_IT_WORKS else "Want notifications from recipes and book-club? Your agent can add them."))
            val buttons = composeRule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button))
            for (i in buttons.fetchSemanticsNodes().indices) {
                val buttonTop = buttons[i].getUnclippedBoundsInRoot().top
                assertTrue("no button in the list", buttonTop < top(hasText(PilotLightCopy.MISSED)) || buttonTop > listEnd)
            }
            apps.value = listOf(PilotLightStatus.AppCounts("recipes"), PilotLightStatus.AppCounts("book-club"))
            inEveryLook { assertShows(PilotLightCopy.MISSED, PilotLightCopy.NOTHING_MISSED) }
            composeRule.onAllNodesWithText(PilotLightCopy.NOTHING_MISSED).assertCountEquals(1)
            assertLacks("recipes", "book-club")
        }
    }

    /**
     * The apps offered the line for the agent share one block after the list: a paragraph
     * naming them in the list's order, joined as English lists are, then one Copy a line button,
     * whose copied line names the same apps. An app with misses that qualifies keeps its row and
     * is named too; a covered app, or one whose notifications were refused, is not.
     */
    @Test
    fun testAppsOfferedTheAgentLineShareOneBlock() {
        val names = mapOf("budget" to "Budget", "recipes" to "Recipes", "notes" to "Notes", "chores" to "Chores")
        val apps = mutableStateOf(listOf<PilotLightStatus.AppCounts>())
        val active = mutableStateOf(false)
        composeRule.setContent {
            Looked(look.value) {
                val computers = mapOf("budget.tail1.ts.net" to PilotLightComputer.Status(PilotLightStatus(apps = apps.value)))
                PilotLightScreen(
                    PilotLightScreenState(active = active.value, boughtHere = active.value, plans = listOf(yearly), computers = computers, name = { slug, _ -> names.getValue(slug) }),
                    onBack = {},
                )
            }
        }
        val clipboard = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().getSystemService(android.content.ClipboardManager::class.java)
        fun copied(): String {
            reach(PilotLightCopy.COPY_LINE).performClick()
            return clipboard.primaryClip?.getItemAt(0)?.text.toString()
        }
        fun top(matcher: SemanticsMatcher) = composeRule.onNode(matcher).getUnclippedBoundsInRoot().top
        val add = " for the moments someone should hear about, like a chore assigned to them."
        val cases = listOf(
            listOf("budget", "recipes", "notes") to ("Want notifications from Budget, Recipes, and Notes? Your agent can add them." to "Add Ovenlight notifications to Budget, Recipes, and Notes$add"),
            listOf("budget", "notes") to ("Want notifications from Budget and Notes? Your agent can add them." to "Add Ovenlight notifications to Budget and Notes$add"),
            listOf("notes") to ("Want notifications from Notes? Your agent can add them." to "Add Ovenlight notifications to Notes$add"),
        )
        for ((slugs, expected) in cases) {
            apps.value = slugs.map { PilotLightStatus.AppCounts(it) }
            val (paragraph, line) = expected
            inEveryLook { assertShows(PilotLightCopy.NOTHING_MISSED, paragraph, PilotLightCopy.COPY_LINE) }
            composeRule.onAllNodesWithText(PilotLightCopy.COPY_LINE).assertCountEquals(1)
            composeRule.onNodeWithContentDescription("Copy a line for your agent about ${line.removePrefix("Add Ovenlight notifications to ").removeSuffix(add)}").assertExists()
            assertTrue("after the list", top(hasText(PilotLightCopy.NOTHING_MISSED)) < top(hasText(paragraph)))
            assertTrue("the button under the paragraph", top(hasText(paragraph)) < top(hasText(PilotLightCopy.COPY_LINE)))
            assertTrue("before the footnote", top(hasText(PilotLightCopy.COPY_LINE)) < top(hasText(PilotLightCopy.FOOTNOTE)))
            assertEquals(line, copied())
            composeRule.mainClock.advanceTimeBy(2_100)
            for (slug in slugs) assertLacks(names.getValue(slug))
        }
        // Recipes missed something and qualifies: its row stays, with no button, and it's named.
        // Chores was refused, and so already sends notifications.
        apps.value = listOf(PilotLightStatus.AppCounts("recipes", missing = 2), PilotLightStatus.AppCounts("chores", refused = 1), PilotLightStatus.AppCounts("notes"))
        val both = "Want notifications from Recipes and Notes? Your agent can add them."
        inEveryLook { assertShows("Recipes", "Opened 2 times with no saved copy.", "Chores", both) }
        assertLacks(PilotLightCopy.NOTHING_MISSED)
        composeRule.onAllNodesWithText(PilotLightCopy.COPY_LINE).assertCountEquals(1)
        assertTrue("the row, then the block", top(hasText("Opened 2 times with no saved copy.")) < top(hasText(both)))
        assertEquals("Add Ovenlight notifications to Recipes and Notes$add", copied())
        composeRule.mainClock.advanceTimeBy(2_100)
        // No app qualifies: every one was refused, then Pilot Light covers them.
        apps.value = listOf(PilotLightStatus.AppCounts("chores", refused = 1))
        assertLacks(PilotLightCopy.COPY_LINE)
        composeRule.onNodeWithText("Want notifications from", substring = true).assertDoesNotExist()
        apps.value = listOf(PilotLightStatus.AppCounts("notes"), PilotLightStatus.AppCounts("budget"))
        assertShows(PilotLightCopy.COPY_LINE)
        active.value = true
        assertLacks(PilotLightCopy.COPY_LINE)
        composeRule.onNodeWithText("Want notifications from", substring = true).assertDoesNotExist()
    }

    /** A subscriber sees that Pilot Light is on and their computers before what it does; anyone else sees what it does first. */
    @Test
    fun testASubscriberSeesStatusBeforeThePitch() {
        val active = mutableStateOf(false)
        composeRule.setContent {
            Looked(look.value) {
                val computers = mapOf("recipes.tail1.ts.net" to PilotLightComputer.Status(PilotLightStatus(apps = listOf(PilotLightStatus.AppCounts("recipes", missing = 2)))))
                PilotLightScreen(PilotLightScreenState(active = active.value, plans = listOf(yearly), computers = computers), onBack = {})
            }
        }
        // Where each sits in the scrolling page, past the screen's edge too.
        fun top(text: String) = composeRule.onNodeWithText(text).getUnclippedBoundsInRoot().top
        assertTrue(top(PilotLightCopy.HEADLINE) < top("recipes"))
        assertTrue(top("recipes") < top(PilotLightCopy.FOOTNOTE))
        active.value = true
        composeRule.waitForIdle()
        assertTrue(top(PilotLightCopy.ON) < top("recipes"))
        assertTrue(top("recipes") < top(PilotLightCopy.HOW_IT_WORKS))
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

    /**
     * A subscriber's screen opens on its status: "Pilot Light is on" as a heading, then Manage
     * subscription as a button, then the sleep alert and what was missed, then what it does.
     * Nothing to buy or restore.
     */
    @Test
    fun testAPlayPurchaseHereCanBeManaged() {
        var managed = 0
        val computers = mapOf(mac to PilotLightComputer.Status(PilotLightStatus(active = true, sleepAlert = SleepAlert(on = true), checkedIn = java.time.Instant.EPOCH, apps = listOf(PilotLightStatus.AppCounts("recipes", missing = 2)))))
        show(PilotLightScreenState(active = true, boughtHere = true, willAutoRenew = false, plans = listOf(yearly, monthly), computers = computers, manage = { managed++ }))
        inEveryLook {
            assertShows("Pilot Light is on", PilotLightCopy.MANAGE, PilotLightCopy.TELL_US)
            assertLacks(PilotLightCopy.MANAGED_ELSEWHERE, PilotLightCopy.TRY_FREE, PilotLightCopy.SUBSCRIBE, PilotLightCopy.RESTORE, "Yearly", "Monthly")
        }
        composeRule.onNodeWithText(PilotLightCopy.ON).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        composeRule.onNode(hasText(PilotLightCopy.MANAGE) and SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button)).assertExists()
        fun top(text: String) = composeRule.onNodeWithText(text).getUnclippedBoundsInRoot().top
        assertTrue(top(PilotLightCopy.ON) < top(PilotLightCopy.MANAGE))
        assertTrue(top(PilotLightCopy.MANAGE) < top(PilotLightCopy.SLEEP_ALERT))
        assertTrue(top(PilotLightCopy.SLEEP_ALERT) < top("recipes"))
        assertTrue(top("recipes") < top(PilotLightCopy.HOW_IT_WORKS))
        reach(PilotLightCopy.MANAGE).performClick()
        assertEquals(1, managed)
    }

    /**
     * Request a refund shows right under Manage subscription, with no scroll before it, for this
     * account's purchase once Play named its order, and asks first: Keep Pilot Light changes
     * nothing. What a request said comes back in a dialog, over the plans too once they show, and
     * one the relay hands to us has Contact us. Never for another store's purchase, one Play
     * named no order for, a pending one, one on hold or beside the plans.
     */
    @Test
    fun testARefundIsOfferedOnlyForAPurchaseHereAndAsksFirst() {
        var said: String? = null
        var refunds = 0
        var helps = 0
        val here = PilotLightScreenState(active = true, boughtHere = true, hasOrder = true, refund = { refunds++; it(said) }, refundHelp = { helps++; null })
        var state by mutableStateOf(here)
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        inEveryLook { assertShows(PilotLightCopy.ON, PilotLightCopy.MANAGE, PilotLightCopy.REFUND) }
        composeRule.onNodeWithText(PilotLightCopy.REFUND).assertIsDisplayed()
        fun top(text: String) = composeRule.onNodeWithText(text).getUnclippedBoundsInRoot().top
        assertTrue(top(PilotLightCopy.MANAGE) < top(PilotLightCopy.REFUND))
        val asks = "${PilotLightCopy.REFUND_CONFIRM} ${PilotLightCopy.REFUND_AGAIN}"
        composeRule.onNodeWithText(PilotLightCopy.REFUND).performClick()
        inEveryLook { assertShows(PilotLightCopy.REFUND_TITLE, asks, PilotLightCopy.REFUND_YES, PilotLightCopy.REFUND_KEEP) }
        composeRule.onNodeWithText(PilotLightCopy.REFUND_KEEP).performClick()
        assertLacks(asks)
        assertEquals(0, refunds)
        fun inDialog(text: String) = composeRule.onNode(hasText(text) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        fun ask() {
            composeRule.onNodeWithText(PilotLightCopy.REFUND).performClick()
            composeRule.onNodeWithText(PilotLightCopy.REFUND_YES).performClick()
        }
        // Each answer comes back in a dialog, as the question was asked, and OK closes it.
        val lines = listOf(PilotLightCopy.REFUND_TRIAL, PilotLightCopy.REFUND_GRACE, PilotLightCopy.REFUND_FAILED, PilotLightCopy.REFUND_ENDED, PilotLightCopy.REFUND_DONE)
        for (line in lines) {
            said = line
            ask()
            assertLacks(asks, "Contact us")
            inEveryLook { inDialog(line); inDialog("OK") }
            composeRule.onNodeWithText("OK").performClick()
            assertLacks(line)
            inEveryLook { assertShows(PilotLightCopy.ON, PilotLightCopy.MANAGE, PilotLightCopy.REFUND) }
        }
        // One the relay hands to us has Contact us too, which opens the draft; OK only closes it.
        said = PilotLightCopy.REFUND_SUPPORT
        for (button in listOf("Contact us", "OK")) {
            ask()
            inEveryLook { inDialog(PilotLightCopy.REFUND_SUPPORT); inDialog("Contact us"); inDialog("OK") }
            composeRule.onNodeWithText(button).performClick()
            assertLacks(PilotLightCopy.REFUND_SUPPORT)
        }
        assertEquals("Contact us drafts the message", 1, helps)
        assertEquals(lines.size + 2, refunds)
        // A refund turns the screen to the plans: its answer stays over them until OK.
        val plans = listOf(yearly, monthly)
        said = PilotLightCopy.REFUND_DONE
        ask()
        state = PilotLightScreenState(plans = plans)
        inDialog(PilotLightCopy.REFUND_DONE)
        composeRule.onNodeWithText("OK").performClick()
        assertShows("Yearly")
        assertLacks(PilotLightCopy.REFUND_DONE)
        for (other in listOf(
            here.copy(boughtHere = false), here.copy(hasOrder = false), here.copy(pending = true, plans = plans),
            here.copy(onHold = true), PilotLightScreenState(boughtOnPlay = true, plans = plans),
        )) {
            state = other
            composeRule.waitForIdle()
            assertLacks(PilotLightCopy.REFUND)
        }
    }

    /**
     * A computer still holding the purchase a refund here just ended raises no warning over the
     * plans: the owner ended it a moment ago. One refusing any other purchase still does, as does
     * that one at a later launch, which holds no mark.
     */
    @Test
    fun testAPurchaseEndedHereRaisesNoWarning() {
        val refused = PilotLightComputer.Status(PilotLightStatus(refused = true, proof = "play:t1"))
        val ended = PilotLightScreenState(plans = listOf(yearly, monthly), computers = mapOf("a.tail1.ts.net" to refused), appsOn = { listOf("Recipes") }, ended = "play:t1")
        var state by mutableStateOf(ended)
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        val warning = PilotLightCopy.refused(listOf("Recipes"))
        inEveryLook { assertShows("Yearly") }
        assertLacks(warning)
        for (other in listOf(ended.copy(ended = "play:t0"), ended.copy(ended = null))) {
            state = other
            composeRule.waitForIdle()
            assertShows(warning)
        }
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
        reach(PilotLightCopy.MANAGE).performClick()
        assertEquals(1, managed)
    }

    /** This account's subscription on hold or paused: the line to resume it or fix the payment, and Manage subscription, in place of the plans. */
    @Test
    fun testAHeldSubscriptionAsksToFixThePaymentInPlaceOfThePlans() {
        var managed = 0
        show(PilotLightScreenState(onHold = true, plans = listOf(yearly, monthly), manage = { managed++ }))
        inEveryLook {
            assertShows(PilotLightCopy.ON_HOLD, PilotLightCopy.MANAGE, PilotLightCopy.RESTORE)
            assertLacks("Yearly", PilotLightCopy.TRY_FREE, PilotLightCopy.SUBSCRIBE, PilotLightCopy.ON, ConnectionCopy.lookingFor(owner = null))
        }
        reach(PilotLightCopy.MANAGE).performClick()
        assertEquals(1, managed)
    }

    /**
     * Held here, but another store's purchase on one of the owner's computers covers: it reads as
     * on, with the line that the held one needs nothing fixed, and Manage for it.
     */
    @Test
    fun testAHeldSubscriptionReadsAsOnWhileAnotherStoreCovers() {
        show(PilotLightScreenState(onHold = true, active = true, boughtOnPlay = true, notificationsOff = true, plans = listOf(yearly, monthly)))
        inEveryLook {
            assertShows(PilotLightCopy.ON, PilotLightCopy.ON_HOLD_COVERED, PilotLightCopy.MANAGED_ELSEWHERE, PilotLightCopy.NOTIFICATIONS_OFF, PilotLightCopy.MANAGE)
            assertLacks(PilotLightCopy.ON_HOLD, "Yearly", PilotLightCopy.SUBSCRIBE)
        }
    }

    /** Held, while this opening's reads of the computers are out: the line that says so, not that Pilot Light is off, since another purchase may cover. */
    @Test
    fun testAHeldSubscriptionWaitsForTheComputersBeforeSayingOff() {
        show(PilotLightScreenState(onHold = true, looking = true, plans = listOf(yearly, monthly)))
        inEveryLook {
            assertShows(ConnectionCopy.lookingFor(owner = null), PilotLightCopy.MANAGE)
            assertLacks(PilotLightCopy.ON_HOLD, PilotLightCopy.ON, "Yearly", PilotLightCopy.SUBSCRIBE)
        }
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

    /** A subscriber who bought on this phone sees no store: no plans, no Subscribe, no Restore subscription, just as one a computer covers. */
    @Test
    fun testASubscriberWhoBoughtHereSeesNoStore() {
        val boughtHere = PilotLightScreenState(active = true, boughtHere = true, plans = listOf(yearly, monthly))
        var state by mutableStateOf(boughtHere)
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        val store = arrayOf("Yearly", "Monthly", PilotLightCopy.TRY_FREE, PilotLightCopy.SUBSCRIBE, PilotLightCopy.RESTORE)
        for (subscriber in listOf(boughtHere, boughtHere.copy(twoSubscriptions = true), boughtHere.copy(boughtHere = false))) {
            state = subscriber
            assertShows(PilotLightCopy.ON)
            assertLacks(*store)
        }
        state = PilotLightScreenState(plans = listOf(yearly, monthly))
        assertShows("Yearly", "Monthly", PilotLightCopy.TRY_FREE, PilotLightCopy.RESTORE)
    }

    /** While this opening's reads of the computers are out, the plans show under the line that says so. */
    @Test
    fun testThePlansShowUnderTheLookingLine() {
        show(PilotLightScreenState(looking = true, plans = listOf(yearly, monthly)))
        inEveryLook {
            assertShows(ConnectionCopy.lookingFor(owner = null), "Yearly", PilotLightCopy.RESTORE)
            assertLacks(PilotLightCopy.ON, PilotLightCopy.MANAGED_ELSEWHERE)
        }
    }

    /** Bought here while another store's subscription covers the owner: the line points at that one, and nothing is offered. */
    @Test
    fun testTheTwoSubscriptionsLineShowsWithThisPhonesPurchase() {
        show(PilotLightScreenState(active = true, boughtHere = true, twoSubscriptions = true, looking = true, plans = listOf(yearly, monthly)))
        inEveryLook {
            assertShows(PilotLightCopy.ON, PilotLightCopy.TWO_SUBSCRIPTIONS, PilotLightCopy.MANAGE)
            assertLacks(ConnectionCopy.lookingFor(owner = null), "Yearly", PilotLightCopy.MANAGED_ELSEWHERE)
        }
    }

    /**
     * Play out of reach says so, with Try again; only a phone whose Play can't take payments hears
     * it's unavailable, and one whose account Play sells no plan to hears that.
     */
    @Test
    fun testPlansPlayCouldNotGiveSayWhy() {
        var retried = 0
        val state = mutableStateOf(PilotLightScreenState(plansProblem = BillingProblem.Offline, retry = { retried++ }))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state.value, onBack = {}) } }
        inEveryLook {
            assertShows(BillingProblem.Offline.message, "Try again")
            assertLacks(PilotLightCopy.UNAVAILABLE)
        }
        reach("Try again").performClick()
        assertEquals(1, retried)
        state.value = state.value.copy(plansProblem = BillingProblem.Unavailable)
        assertShows(PilotLightCopy.UNAVAILABLE)
        assertLacks(BillingProblem.Offline.message, "Try again")
        // Play answered with no plan for this account: its Play works, it just isn't sold there.
        state.value = state.value.copy(plansProblem = (PilotLightPlans.answer(emptyList()) as PlayPlans.Failed).problem)
        assertShows(PilotLightCopy.NOT_SOLD)
        assertLacks(PilotLightCopy.UNAVAILABLE, BillingProblem.Offline.message, "Try again")
        // Any other failure of Play's says so, and still offers Try again, but doesn't blame the connection.
        state.value = state.value.copy(plansProblem = BillingProblem.Failed)
        assertShows("Google Play couldn’t load the plans. Try again in a moment.", "Try again")
        assertLacks(BillingProblem.Offline.message, PilotLightCopy.NOT_SOLD)
    }

    /** Android only: back from fixing Google Play, plans it couldn't give are asked for again, and plans it gave aren't. */
    @Test
    fun testComingBackAsksAgainForPlansPlayCouldNotGive() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle get() = registry
        }
        fun comeBack() = composeRule.runOnIdle {
            owner.registry.currentState = Lifecycle.State.STARTED
            owner.registry.currentState = Lifecycle.State.RESUMED
        }
        var retried = 0
        val state = mutableStateOf(PilotLightScreenState(plansProblem = BillingProblem.Unavailable, retry = { retried++ }))
        composeRule.setContent { CompositionLocalProvider(LocalLifecycleOwner provides owner) { PilotLightScreen(state.value, onBack = {}) } }
        composeRule.runOnIdle { assertEquals("opening asked already", 0, retried) }
        comeBack()
        composeRule.runOnIdle { assertEquals(1, retried) }
        state.value = state.value.copy(plansProblem = null, plans = listOf(yearly))
        comeBack()
        composeRule.runOnIdle { assertEquals(1, retried) }
    }

    /** Android only: a restore that meets the plans' own problem says it once, under Restore subscription, with Try again still there. */
    @Test
    fun testARestoreThatMeetsThePlansProblemSaysItOnce() {
        composeRule.setContent {
            PilotLightScreen(PilotLightScreenState(plansProblem = BillingProblem.Offline, restore = { it(BillingProblem.Offline.message) }), onBack = {})
        }
        reach(PilotLightCopy.RESTORE).performClick()
        composeRule.onAllNodesWithText(BillingProblem.Offline.message).assertCountEquals(1)
        composeRule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite) and hasText(BillingProblem.Offline.message)).assertExists()
        assertShows("Try again")
    }

    /** A Restore subscription they tapped says what Play found when nothing else on the screen changes, and a restore on a return says nothing. */
    @Test
    fun testARestoreTheyTappedSaysWhatPlayFound() {
        var found: String? = PilotLightCopy.RESTORE_NONE
        composeRule.setContent { PilotLightScreen(PilotLightScreenState(plans = listOf(yearly, monthly), restore = { it(found) }), onBack = {}) }
        assertLacks(PilotLightCopy.RESTORE_NONE)
        reach(PilotLightCopy.RESTORE).performClick()
        assertShows(PilotLightCopy.RESTORE_NONE)
        found = BillingProblem.Offline.message
        reach(PilotLightCopy.RESTORE).performClick()
        assertShows(BillingProblem.Offline.message)
        assertLacks(PilotLightCopy.RESTORE_NONE)
        found = null
        reach(PilotLightCopy.RESTORE).performClick()
        assertLacks(BillingProblem.Offline.message)
    }

    /** Android only: while Play is asked, Restore subscription waits with its spinner and takes no second tap. */
    @Test
    fun testARestoreTakesOneTapUntilPlayAnswers() {
        var asked = 0
        var answer: ((String?) -> Unit)? = null
        composeRule.setContent { PilotLightScreen(PilotLightScreenState(plans = listOf(yearly), restore = { asked++; answer = it }), onBack = {}) }
        reach(PilotLightCopy.RESTORE).performClick()
        reach(PilotLightCopy.RESTORE).assertIsNotEnabled().performClick()
        composeRule.runOnIdle { assertEquals(1, asked) }
        composeRule.runOnIdle { answer!!(PilotLightCopy.RESTORE_NONE) }
        assertShows(PilotLightCopy.RESTORE_NONE)
        reach(PilotLightCopy.RESTORE).assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(2, asked) }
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
            reach("Privacy policy").getBoundsInRoot().left,
            reach("Open settings").getBoundsInRoot().left,
        )
        reach("Open settings").performClick()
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
            assertShows("Yearly", PilotLightCopy.terms(yearly), "Monthly", PilotLightCopy.terms(monthly), PilotLightCopy.TRY_FREE, PilotLightCopy.RENEWS, PilotLightCopy.RESTORE)
            assertLacks(PilotLightCopy.ON, PilotLightCopy.MANAGE, PilotLightCopy.MANAGED_ELSEWHERE)
        }
        reach("Monthly").performClick()
        reach(PilotLightCopy.SUBSCRIBE).performClick()
        assertEquals(listOf(monthly), bought)
    }
    private val mac = "riley-mac.tail1.ts.net"
    private val computer = PilotLightCopy.computer(null, listOf("Recipes"))

    private fun alerting(alert: SleepAlert?, name: String? = null, checkedIn: java.time.Instant? = java.time.Instant.EPOCH) =
        mapOf(mac to PilotLightComputer.Status(PilotLightStatus(active = true, sleepAlert = alert, computer = name, checkedIn = checkedIn, answered = java.time.Instant.EPOCH)))

    private fun openSheet() = reach(PilotLightCopy.SLEEP_ALERT).performClick()

    /** An offset beyond a day either way isn't a zone: it reads as none, so the zone label can't overflow. */
    @Test
    fun testAnOffsetBeyondADayReadsAsNone() {
        fun offset(value: String) = PilotLightStatus.decode("""{"alerts": true, "alertsDefault": false, "utcOffset": $value}""".toByteArray()).sleepAlert?.utcOffset
        assertNull(offset(Long.MAX_VALUE.toString()))
        assertNull(offset("4294967356"))
        assertNull(offset("1441"))
        assertEquals(-1440, offset("-1440"))
        assertEquals(840, offset("840"))
    }

    /**
     * Each owner computer's Sleep alert row says On, Off or the quiet window, as the computer's
     * view has it, while Pilot Light is on. With more than one, each row's header names its
     * computer, or without a name, its apps. A computer remembered from an earlier launch, which
     * hasn't answered in this one, has no row.
     */
    @Test
    fun testTheSleepAlertRowShowsTheSetting() {
        val view = PilotLightStatus.decode(
            """{"active": true, "alerts": true, "alertsDefault": false, "quiet": {"from": "23:00", "to": "07:00"}, "utcOffset": -300, "computer": "riley-mini", "checkedIn": "2026-11-02T15:04:05.123456789-05:00", "apps": []}""".toByteArray(),
        )
        assertEquals(SleepAlert(on = true, byDefault = false, quiet = QuietHours.NIGHT, utcOffset = -300), view.sleepAlert)
        assertEquals("riley-mini", view.computer)
        assertEquals("a quiet window of no length is none", null, PilotLightStatus.decode("""{"alerts": true, "quiet": {"from": "07:00", "to": "07:00"}}""".toByteArray()).sleepAlert?.quiet)
        assertEquals("a view without alerts has none", null, PilotLightStatus.decode("""{"active": true}""".toByteArray()).sleepAlert)

        var state by mutableStateOf(PilotLightScreenState(active = true, computers = mapOf(mac to PilotLightComputer.Status(view))))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        inEveryLook { assertShows(PilotLightCopy.SLEEP_ALERT, "Quiet 11\u00A0PM to 7\u00A0AM") }
        assertLacks("riley-mini")
        val pantry = "pantry-pc.tail1.ts.net"
        state = state.copy(
            computers = state.computers + (pantry to PilotLightComputer.Status(PilotLightStatus(active = true, sleepAlert = SleepAlert(on = false)))),
            appsOn = { if (it == pantry) listOf("Pantry") else listOf("Recipes") },
        )
        inEveryLook { assertShows("riley-mini", "The computer with Pantry") }
        state = state.copy(computers = state.computers - pantry)
        state = state.copy(computers = alerting(SleepAlert(on = true)))
        assertShows(PilotLightCopy.ALERT_ON)
        state = state.copy(computers = alerting(SleepAlert(on = false, quiet = QuietHours.NIGHT)))
        assertShows(PilotLightCopy.ALERT_OFF)
        state = state.copy(computers = alerting(SleepAlert(on = true, quiet = QuietHours(java.time.LocalTime.of(22, 30), java.time.LocalTime.of(6, 0)))))
        assertShows("Quiet 10:30\u00A0PM to 6\u00A0AM")
        state = state.copy(computers = alerting(null))
        assertLacks(PilotLightCopy.SLEEP_ALERT)
        state = state.copy(computers = alerting(SleepAlert(on = true)), active = false)
        assertLacks(PilotLightCopy.SLEEP_ALERT)
    }

    /**
     * Android only: with the sleep alert's channel turned off in Android's settings, and the
     * app's on, the screen says so with the way to it, and the row doesn't wait to be watched.
     */
    @Test
    fun testASleepAlertBlockedInSettingsIsNamed() {
        var opened = 0
        var state by mutableStateOf(
            PilotLightScreenState(
                active = true, boughtHere = true, computers = alerting(SleepAlert(on = true), checkedIn = null),
                sleepAlertShows = false, openSleepAlertSettings = { opened++ },
            ),
        )
        composeRule.setContent { PilotLightScreen(state, onBack = {}) }
        assertShows(PilotLightCopy.SLEEP_ALERT_BLOCKED, "Open settings", PilotLightCopy.ALERT_BLOCKED)
        assertLacks(PilotLightCopy.ALERT_NOT_WATCHED)
        reach("Open settings").performClick()
        assertEquals(1, opened)
        state = state.copy(notificationsOff = true)
        assertShows(PilotLightCopy.NOTIFICATIONS_OFF)
        assertLacks(PilotLightCopy.SLEEP_ALERT_BLOCKED)
        state = state.copy(notificationsOff = false, sleepAlertShows = true)
        assertLacks(PilotLightCopy.SLEEP_ALERT_BLOCKED, "Open settings")
        assertShows(PilotLightCopy.ALERT_NOT_WATCHED)
    }

    /**
     * With notifications off, the sheet says so with the way to Android's settings, as the Pilot
     * Light screen does, though the computer is away and its own settings can't change. So does
     * the sleep alert's channel turned off, while the alert is on.
     */
    @Test
    fun testTheSleepAlertOpensSettingsWhileNotificationsAreOff() {
        var opened = 0
        var channelOpened = 0
        var state by mutableStateOf(
            PilotLightScreenState(
                active = true, computers = alerting(SleepAlert(on = true)), away = setOf(mac), appsOn = { listOf("Recipes") },
                notificationsOff = true, openNotificationSettings = { opened++ }, openSleepAlertSettings = { channelOpened++ },
            ),
        )
        composeRule.setContent { PilotLightScreen(state, onBack = {}) }
        openSheet()
        // The screen's and the sheet's.
        composeRule.onAllNodesWithText(PilotLightCopy.NOTIFICATIONS_OFF).assertCountEquals(2)
        composeRule.onAllNodesWithText("Open settings").assertCountEquals(2)
        val inSheet = hasText("Open settings") and hasAnyAncestor(isDialog())
        composeRule.onNode(inSheet).performScrollTo().assertIsEnabled().performClick()
        assertEquals(1, opened)
        reach(PilotLightCopy.alertSwitch(computer)).assertIsNotEnabled()

        state = state.copy(notificationsOff = false, sleepAlertShows = false)
        composeRule.onAllNodesWithText(PilotLightCopy.SLEEP_ALERT_BLOCKED).assertCountEquals(2)
        composeRule.onAllNodesWithText("Open settings").assertCountEquals(2)
        composeRule.onNode(inSheet).performScrollTo().performClick()
        assertEquals(1, channelOpened)
        state = state.copy(sleepAlertShows = true)
        composeRule.onAllNodesWithText("Open settings").assertCountEquals(0)
    }

    /** Android's setting blocks nothing the person wants when no computer's sleep alert is on: off on purpose, answered too old to have one, or none there. A computer not heard from this launch may have it on. */
    @Test
    fun testTheBlockedSleepAlertWarningWaitsForAnAlertThatIsOn() {
        var state by mutableStateOf(
            PilotLightScreenState(active = true, boughtHere = true, computers = alerting(SleepAlert(on = false), checkedIn = null), sleepAlertShows = false),
        )
        composeRule.setContent { PilotLightScreen(state, onBack = {}) }
        assertLacks(PilotLightCopy.SLEEP_ALERT_BLOCKED)
        state = state.copy(computers = alerting(null))
        assertLacks(PilotLightCopy.SLEEP_ALERT_BLOCKED)
        state = state.copy(computers = emptyMap())
        assertLacks(PilotLightCopy.SLEEP_ALERT_BLOCKED)
        state = state.copy(computers = mapOf(mac to PilotLightComputer.Status(PilotLightStatus(active = true, expires = java.time.Instant.EPOCH))))
        assertShows(PilotLightCopy.SLEEP_ALERT_BLOCKED)
        state = state.copy(computers = alerting(SleepAlert(on = true), checkedIn = null))
        assertShows(PilotLightCopy.SLEEP_ALERT_BLOCKED)
    }

    /** On only while the relay is watching: the connector sends `checkedIn` only then, as `ovenlight status` reads it. */
    @Test
    fun testTheSleepAlertRowSaysWhenTheRelayIsntWatching() {
        val watched = PilotLightStatus.decode(
            """{"active": true, "alerts": true, "alertsDefault": false, "checkedIn": "2026-11-02T15:04:05.123456789-05:00", "apps": []}""".toByteArray(),
        )
        assertEquals("Go's nanoseconds", java.time.Instant.parse("2026-11-02T20:04:05.123456789Z"), watched.checkedIn)
        var state by mutableStateOf(PilotLightScreenState(active = true, computers = mapOf(mac to PilotLightComputer.Status(watched))))
        composeRule.setContent { PilotLightScreen(state, onBack = {}) }
        assertShows(PilotLightCopy.ALERT_ON)
        state = state.copy(computers = alerting(SleepAlert(on = true, quiet = QuietHours.NIGHT), checkedIn = null))
        assertShows(PilotLightCopy.ALERT_NOT_WATCHED)
        state = state.copy(computers = alerting(SleepAlert(on = false), checkedIn = null))
        assertShows(PilotLightCopy.ALERT_OFF)
        val elsewhere = PilotLightStatus.decode("""{"active": true, "alerts": true, "alertsDefault": false, "sleepWatchedElsewhere": true}""".toByteArray())
        assertTrue("another purchase's watch covers it", elsewhere.watched)
        state = state.copy(computers = mapOf(mac to PilotLightComputer.Status(elsewhere)))
        assertShows(PilotLightCopy.ALERT_ON)
    }

    /** [text] on one line, as the smallest phone draws it at the default text size. */
    private fun assertOneLine(text: String) {
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        composeRule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        assertEquals(text, 1, layouts.single().lineCount)
    }

    /**
     * A computer that didn't answer at the last look can't be reached, ahead of whether it's
     * watched or quiet, since what it shows is from before. Off stays Off.
     */
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun testTheAlertRowSaysWhenItsComputerCantBeReached() {
        var state by mutableStateOf(PilotLightScreenState(active = true, computers = alerting(SleepAlert(on = true)), away = setOf(mac)))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        inEveryLook { assertShows(PilotLightCopy.ALERT_CANT_BE_REACHED) }
        assertOneLine(PilotLightCopy.ALERT_CANT_BE_REACHED)
        assertLacks(PilotLightCopy.ALERT_ON)
        state = state.copy(computers = alerting(SleepAlert(on = true, quiet = QuietHours.NIGHT), checkedIn = null))
        assertShows(PilotLightCopy.ALERT_CANT_BE_REACHED)
        assertLacks(PilotLightCopy.ALERT_NOT_WATCHED, "Quiet 11 PM to 7 AM")
        state = state.copy(computers = alerting(SleepAlert(on = false)))
        assertShows(PilotLightCopy.ALERT_OFF)
        assertLacks(PilotLightCopy.ALERT_CANT_BE_REACHED)
        state = state.copy(computers = alerting(SleepAlert(on = true)), away = emptySet())
        assertShows(PilotLightCopy.ALERT_ON)
        assertLacks(PilotLightCopy.ALERT_CANT_BE_REACHED)
    }

    /** Off by the connector's default reads as for a laptop, as the sheet says why; off by the owner's choice, plain Off. */
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun testTheAlertRowSaysWhyALaptopsAlertIsOff() {
        var state by mutableStateOf(decoded("""{"active": true, "alerts": false, "alertsDefault": true, "checkedIn": "2026-11-02T15:04:05Z"}"""))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        inEveryLook { assertShows(PilotLightCopy.ALERT_OFF_FOR_A_LAPTOP) }
        assertOneLine(PilotLightCopy.ALERT_OFF_FOR_A_LAPTOP)
        assertLacks(PilotLightCopy.ALERT_OFF)
        val laptop = state
        state = state.copy(computers = alerting(SleepAlert(on = false)))
        assertShows(PilotLightCopy.ALERT_OFF)
        assertLacks(PilotLightCopy.ALERT_OFF_FOR_A_LAPTOP)
        state = state.copy(computers = alerting(SleepAlert(on = true, byDefault = true)))
        assertShows(PilotLightCopy.ALERT_ON)
        // The sheet the row opens says why.
        state = laptop
        openSheet()
        assertShows(PilotLightCopy.DEFAULT_OFF)
    }

    private fun decoded(json: String, apps: List<String> = listOf("Chores")) =
        PilotLightScreenState(active = true, computers = mapOf(mac to PilotLightComputer.Status(PilotLightStatus.decode(json.toByteArray()))), appsOn = { apps }, phoneOffset = -300)

    private val fullLine = "Notifications from the computer with Chores reach up to 15 different phones in any 30 days. It was at 15 this week, so notifications to any more phones weren’t delivered. " +
        "A phone counts for 30 days after its last notification. To make room, remove guests who no longer use your apps."

    /**
     * A subscriber at the phone limit reads the line once: the footnote about it leaves while a
     * computer's warning says it, and is back in every other state, the warnings ahead of it too.
     */
    @Test
    fun testTheLimitFootnoteHidesWhileTheLimitWarningShows() {
        val now = java.time.Instant.now()
        var state by mutableStateOf(decoded("""{"active": true, "apps": [{"slug": "chores", "phoneLimit": 2}]}"""))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        inEveryLook { assertShows(fullLine, PilotLightCopy.FOOTNOTE) }
        assertLacks(PilotLightCopy.PHONES)
        state = decoded("""{"active": true, "apps": [{"slug": "chores"}]}""")
        assertShows(PilotLightCopy.PHONES)
        // A pause or a refused purchase is the warning on screen instead.
        state = decoded("""{"active": true, "mailboxHeldUntil": "${now.plus(java.time.Duration.ofHours(3))}", "mailboxHeldFor": "rate_limited", "apps": [{"slug": "chores", "phoneLimit": 2}]}""")
        assertLacks(fullLine)
        assertShows(PilotLightCopy.PHONES)
        state = decoded("""{"active": false, "refused": true, "apps": [{"slug": "chores", "phoneLimit": 2}]}""").copy(active = false, plans = listOf(yearly))
        assertLacks(fullLine)
        assertShows(PilotLightCopy.PHONES)
    }

    /** The relay's phone line held an app's notifications back: the computer's warning says why and how to make room, ahead of the sleep alert's. */
    @Test
    fun testAFullPhoneLineWarns() {
        show(decoded("""{"active": true, "alerts": true, "alertsDefault": false, "sleepPhoneLimit": 1, "apps": [{"slug": "chores", "phoneLimit": 2}, {"slug": "recipes"}]}"""))
        inEveryLook { assertShows(fullLine) }
        composeRule.onNodeWithText("The sleep alert for", substring = true).assertDoesNotExist()
    }

    /** The relay holds the sleep alert back from the owner's phones past its line, as `ovenlight status` says, naming the computer as the sleep alert does. */
    @Test
    fun testASleepAlertPastItsLineWarns() {
        var state by mutableStateOf(decoded("""{"active": true, "alerts": true, "alertsDefault": false, "sleepPhoneLimit": 2, "apps": []}"""))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        val rest = " It reaches 20 phones at most, including any that got your apps’ notifications in the last 30 days. To make room, remove guests who no longer use your apps."
        inEveryLook { assertShows("The sleep alert for the computer with Chores can’t reach 2 of your phones.$rest") }
        state = decoded("""{"active": true, "alerts": true, "alertsDefault": false, "sleepPhoneLimit": 1, "computer": "riley-mini", "apps": []}""")
        assertShows("The sleep alert for riley-mini can’t reach 1 of your phones.$rest")
    }

    /**
     * Copies wait out the relay's rate limit until the time it gave, in the phone's time, ahead of
     * the phone line's warning, while that's more than 5 minutes away.
     */
    @Test
    fun testAMailboxPausedForTheDayWarns() {
        val now = java.time.Instant.now()
        fun held(until: java.time.Instant) =
            decoded("""{"active": true, "mailboxHeldUntil": "$until", "mailboxHeldFor": "rate_limited", "apps": [{"slug": "chores", "phoneLimit": 2}]}""")
        val paused = "The computer with Chores won’t send new copies until 7\u00A0PM. It has sent as many as Pilot Light takes for now."
        var state by mutableStateOf(held(now.truncatedTo(java.time.temporal.ChronoUnit.DAYS).plus(java.time.Duration.ofDays(2))))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        inEveryLook { assertShows(paused) }
        assertLacks(fullLine)
        state = held(now.plus(java.time.Duration.ofMinutes(4)))
        assertShows(fullLine)
        composeRule.onNodeWithText("won’t send new copies", substring = true).assertDoesNotExist()
    }

    /** The lock takes the screen apart: the sleep alert sheet open on the Settings sheet's place comes back open. */
    @Test
    fun testTheSleepAlertSheetComesBackAfterTheLock() {
        val state = PilotLightScreenState(active = true, computers = alerting(SleepAlert(on = true, utcOffset = 0), "riley-mini"), appsOn = { listOf("Recipes") }, phoneOffset = 0)
        val place = RootSheet.Settings(SettingsPage.PilotLight)
        var locked by mutableStateOf(false)
        composeRule.setContent { Looked(look.value) { if (!locked) PilotLightScreen(state, onBack = {}, alertHost = place.alertHost) } }
        openSheet()
        assertShows(PilotLightCopy.alertSwitch("riley-mini"))
        assertEquals(mac, place.alertHost.value)
        composeRule.runOnIdle { locked = true }
        composeRule.runOnIdle { locked = false }
        assertShows(PilotLightCopy.alertSwitch("riley-mini"))
    }

    /**
     * Each control in the sheet, which names the computer as its sleep alert does, sends only what
     * it changed through `PUT /v1/pilot-light/alerts`: quiet hours on, as a night's, then off,
     * then the alert off.
     */
    @Test
    fun testTheSleepAlertSavesAPartialChange() {
        val changes = mutableListOf<Pair<String, SleepAlertChange>>()
        val computer = "riley-mini"
        var alert = SleepAlert(on = true, utcOffset = 0)
        var state by mutableStateOf(PilotLightScreenState(active = true, computers = alerting(alert, computer), appsOn = { listOf("Recipes") }, phoneOffset = 0))
        // As the store does with the computer's answer.
        state = state.copy(changeAlert = { host, wanted ->
            val change = SleepAlertChange(alert, wanted)
            changes += host to change
            alert = alert.taking(change)
            state = state.copy(computers = alerting(alert, computer))
        })
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        openSheet()
        inEveryLook {
            assertShows(
                "Alert me when riley-mini can’t be reached", PilotLightCopy.QUIET_HOURS,
                "riley-mini can sleep then without an alert. If it still can’t be reached when they end, the alert comes within about 11 minutes.",
            )
        }
        assertLacks(PilotLightCopy.FROM, PilotLightCopy.computersTime(0))
        reach(PilotLightCopy.QUIET_HOURS).performClick()
        assertEquals(listOf("""{"quiet":{"from":"23:00","to":"07:00"}}"""), changes.map { (_, change) -> change.body.toString() })
        inEveryLook { assertShows(PilotLightCopy.FROM, "11\u00A0PM", PilotLightCopy.TO, "7\u00A0AM") }
        reach(PilotLightCopy.QUIET_HOURS).performClick()
        reach(PilotLightCopy.alertSwitch(computer)).performClick()
        assertEquals(
            listOf("""{"quiet":{"from":"23:00","to":"07:00"}}""", """{"quiet":null}""", """{"on":false}"""),
            changes.map { (_, change) -> change.body.toString() },
        )
        assertEquals(listOf(mac, mac, mac), changes.map { it.first })
        assertLacks(PilotLightCopy.QUIET_HOURS)

        val request = AdminAPI.request(mac, "PUT", "/v1/pilot-light/alerts", SleepAlertChange(SleepAlert(on = false), SleepAlert(on = true)).body!!)!!
        assertEquals("https://$mac:8443/v1/pilot-light/alerts", request.url.toString())
        assertEquals("1", request.header(AdminAPI.header))
        assertEquals("application/json", request.header("Content-Type"))
        assertEquals("""{"on":true}""", okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())

        val unset = SleepAlert(on = false, byDefault = true)
        assertEquals("""{"on":true}""", SleepAlertChange(unset, SleepAlert(on = true)).body.toString())
        assertEquals("set to what the default was", """{"on":false}""", SleepAlertChange(unset, SleepAlert(on = false)).body.toString())
        // The sheet never resets the switch to the default, so an edit made while another phone pinned it leaves it.
        assertEquals(null, SleepAlertChange(SleepAlert(on = true), SleepAlert(on = true, byDefault = true)).body)
        assertEquals(null, SleepAlertChange(SleepAlert(on = false), SleepAlert(on = true, byDefault = true)).body)
        assertEquals(
            """{"quiet":{"from":"23:00","to":"07:00"}}""",
            SleepAlertChange(SleepAlert(on = false), SleepAlert(on = true, byDefault = true, quiet = QuietHours.NIGHT)).body.toString(),
        )
    }

    /** The sheet closes as Pilot Light lapses, and stays closed when it comes back. */
    @Test
    fun testTheSleepAlertClosesAsPilotLightLapses() {
        var state by mutableStateOf(PilotLightScreenState(active = true, computers = alerting(SleepAlert(on = true)), appsOn = { listOf("Recipes") }))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        openSheet()
        assertShows(PilotLightCopy.QUIET_HOURS)
        state = state.copy(active = false)
        assertLacks(PilotLightCopy.QUIET_HOURS)
        state = state.copy(active = true)
        assertShows(PilotLightCopy.SLEEP_ALERT)
        assertLacks(PilotLightCopy.QUIET_HOURS)
    }

    /** Under the switch, while the owner never set it, why it's on or off. Quiet hours name the computer's time when it isn't the phone's. */
    @Test
    fun testTheDefaultSaysWhy() {
        var state by mutableStateOf(PilotLightScreenState(active = true, computers = alerting(SleepAlert(on = false, byDefault = true, utcOffset = -300)), phoneOffset = 60))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        openSheet()
        inEveryLook { assertShows(PilotLightCopy.DEFAULT_OFF) }
        assertLacks(PilotLightCopy.DEFAULT_ON)
        state = state.copy(computers = alerting(SleepAlert(on = true, byDefault = true, quiet = QuietHours.NIGHT, utcOffset = -300)))
        inEveryLook { assertShows(PilotLightCopy.DEFAULT_ON, PilotLightCopy.computersTime(-300)) }
        assertEquals("In the computer’s own time (UTC-5)", PilotLightCopy.computersTime(-300))
        assertEquals("In the computer’s own time (UTC+5:30)", PilotLightCopy.computersTime(330))
        state = state.copy(computers = alerting(SleepAlert(on = true, byDefault = false, quiet = QuietHours.NIGHT, utcOffset = 60)))
        assertLacks(PilotLightCopy.DEFAULT_ON, PilotLightCopy.DEFAULT_OFF, PilotLightCopy.computersTime(60))
    }

    /**
     * While the computer can't be reached the sheet shows its settings read-only and says why. A
     * look it doesn't answer leaves it away, and an answer shows.
     */
    @Test
    fun testTheSheetIsReadOnlyWhileTheComputerIsAway() {
        val changes = mutableListOf<SleepAlert>()
        show(
            PilotLightScreenState(
                active = true, computers = alerting(SleepAlert(on = true, quiet = QuietHours.NIGHT)), away = setOf(mac),
                appsOn = { listOf("Recipes") }, changeAlert = { _, wanted -> changes += wanted },
            ),
        )
        openSheet()
        inEveryLook { assertShows(PilotLightCopy.changeWhileOnline(computer), PilotLightCopy.alertSwitch(computer), "11\u00A0PM") }
        composeRule.onNodeWithText(PilotLightCopy.changeWhileOnline(computer)).assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        for (control in listOf(PilotLightCopy.alertSwitch(computer), PilotLightCopy.QUIET_HOURS, PilotLightCopy.FROM)) {
            reach(control).assertIsNotEnabled().performClick()
        }
        assertEquals(emptyList<SleepAlert>(), changes)

        kotlinx.coroutines.test.runTest {
            val computers = FakeComputers(mac to PilotLightStatus(active = true, sleepAlert = SleepAlert(on = true)))
            val store = PilotLightStore(MemoryStore(), computers, makeBilling = { error("no billing") }, scope = this)
            store.look(emptyList())
            assertEquals(emptySet<String>(), store.away.value)
            computers.unreachable += mac
            store.look(emptyList())
            assertEquals("not reached, it keeps its last answer", setOf(mac), store.away.value)
            assertEquals(SleepAlert(on = true), (store.computerStates.value[mac] as PilotLightComputer.Status).status.sleepAlert)
            computers.unreachable.clear()
            store.look(emptyList())
            assertEquals("its next answer clears it", emptySet<String>(), store.away.value)
            computers.unreachable += mac
            store.look(emptyList())
            computers.unreachable.clear()
            store.changeAlert(mac, SleepAlert(on = false))
            assertEquals("and so does a change's", emptySet<String>(), store.away.value)
            assertEquals(SleepAlert(on = false), (store.computerStates.value[mac] as PilotLightComputer.Status).status.sleepAlert)
        }
    }

    /**
     * A change the computer refuses puts its last answer back and shows its words, as the app
     * shows a connector's, without counting it away: it answered. A change it doesn't answer
     * counts it away.
     */
    @Test
    fun testARefusedChangeShowsTheComputersWords() {
        var answer: FetchResponse? = FetchResponse(400, """{"error":"quiet hours can't be longer than 23 hours","code":"bad_request"}""".toByteArray())
        val client = AdminClient(mac) { answer }
        val change = SleepAlertChange(SleepAlert(on = true), SleepAlert(on = false))
        kotlinx.coroutines.test.runTest {
            assertEquals(PilotLightAnswer.Refused("Quiet hours can't be longer than 23 hours"), client.pilotLightAlerts(change))
            answer = FetchResponse(200, "<html>".toByteArray())
            assertEquals(
                PilotLightAnswer.Refused("The Ovenlight connector on this computer sent a reply this version of the app doesn’t understand. Update both to the latest version."),
                client.pilotLightAlerts(change),
            )
            answer = null
            assertEquals(PilotLightAnswer.Failed, client.pilotLightAlerts(change))

            val last = SleepAlert(on = true, byDefault = true)
            val computers = FakeComputers(mac to PilotLightStatus(active = true, sleepAlert = last))
            val store = PilotLightStore(MemoryStore(), computers, makeBilling = { error("no billing") }, scope = this)
            store.look(emptyList())
            computers.alertRefusals[mac] = "Quiet hours can't be longer than 23 hours"
            store.changeAlert(mac, SleepAlert(on = false))
            assertEquals(last, (store.computerStates.value[mac] as PilotLightComputer.Status).status.sleepAlert)
            assertEquals(emptyMap<String, SleepAlert>(), store.alertsWanted.value)
            assertEquals(mapOf(mac to AlertProblem.Refused("Quiet hours can't be longer than 23 hours")), store.alertProblems.value)
            assertEquals(emptySet<String>(), store.away.value)
            computers.alertRefusals.clear()
            store.changeAlert(mac, SleepAlert(on = false))
            assertEquals("the next change clears it", emptyMap<String, String>(), store.alertProblems.value)
            computers.alertRefusals[mac] = "Quiet hours can't be longer than 23 hours"
            store.changeAlert(mac, SleepAlert(on = true))
            store.alertSheetClosed(mac)
            assertEquals("and so does closing its sheet", emptyMap<String, String>(), store.alertProblems.value)
        }

        var problems by mutableStateOf(mapOf<String, AlertProblem>(mac to AlertProblem.Refused("Quiet hours can't be longer than 23 hours")))
        composeRule.setContent {
            Looked(look.value) {
                PilotLightScreen(
                    PilotLightScreenState(active = true, computers = alerting(SleepAlert(on = true)), alertProblems = problems, alertSheetClosed = { problems = problems - it }),
                    onBack = {},
                )
            }
        }
        openSheet()
        inEveryLook { assertShows("Quiet hours can't be longer than 23 hours") }
        // Closed, the sheet forgets them, so they don't show again when it next opens.
        composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)).performSemanticsAction(SemanticsActions.Dismiss)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(PilotLightCopy.QUIET_HOURS).assertDoesNotExist()
        openSheet()
        composeRule.onNodeWithText("Quiet hours can't be longer than 23 hours").assertDoesNotExist()
    }

    /** A change the computer didn't answer says to make it while the computer is online, once, away or not. */
    @Test
    fun testAnUnansweredChangeSaysSoOnce() {
        var state by mutableStateOf(
            PilotLightScreenState(
                active = true, computers = alerting(SleepAlert(on = true)), alertProblems = mapOf(mac to AlertProblem.Unanswered), appsOn = { listOf("Recipes") },
            ),
        )
        show(state)
        openSheet()
        inEveryLook { assertShows(PilotLightCopy.changeWhileOnline(computer)) }
        composeRule.onAllNodesWithText(PilotLightCopy.changeWhileOnline(computer)).assertCountEquals(1)
        state = state.copy(away = setOf(mac))
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText(PilotLightCopy.changeWhileOnline(computer)).assertCountEquals(1)
    }

    /**
     * A window put back while its picker is open, as when the computer refuses the change or
     * doesn't answer, takes the picker with it: the picker doesn't open by itself when quiet
     * hours show again.
     */
    @Test
    fun testAWindowPutBackTakesItsPickerAlong() {
        val night = SleepAlert(on = true, quiet = QuietHours.NIGHT)
        var wanted by mutableStateOf(mapOf(mac to night))
        composeRule.setContent {
            Looked(look.value) { PilotLightScreen(PilotLightScreenState(active = true, computers = alerting(SleepAlert(on = true)), alertsWanted = wanted), onBack = {}) }
        }
        openSheet()
        reach(PilotLightCopy.FROM).performClick()
        composeRule.onNodeWithText("OK").assertIsDisplayed()
        wanted = emptyMap()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("OK").assertDoesNotExist()
        wanted = mapOf(mac to night)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("OK").assertDoesNotExist()
        composeRule.onAllNodesWithText(PilotLightCopy.FROM).assertCountEquals(1)
    }

    /**
     * A window the connector would refuse isn't sent: the picker says why, and OK waits for one
     * it takes. 23 hours is the most.
     */
    @Test
    fun testTheSheetSaysWhyAQuietWindowWontSave() {
        fun at(time: String) = java.time.LocalTime.parse(time)
        val on = SleepAlert(on = true, byDefault = true)
        for ((from, to, problem) in listOf(
            Triple("07:00", "07:00", "Quiet hours can’t start and end at the same time."),
            Triple("07:00", "06:59", "Quiet hours can’t be longer than 23 hours."),
            Triple("22:00", "21:30", "Quiet hours can’t be longer than 23 hours."),
        )) {
            val quiet = QuietHours(at(from), at(to))
            assertEquals("$from to $to", problem, quiet.problem)
            assertEquals(null, SleepAlertChange(on, on.copy(quiet = quiet)).body)
        }
        for ((from, to) in listOf("07:00" to "06:00", "23:00" to "07:00", "00:00" to "23:00")) {
            assertEquals("$from to $to: 23 hours at most", null, QuietHours(at(from), at(to)).problem)
        }

        val wanted = mutableListOf<SleepAlert>()
        show(
            PilotLightScreenState(
                active = true, computers = alerting(SleepAlert(on = true, quiet = QuietHours(at("07:30"), at("08:00")))),
                changeAlert = { _, alert -> wanted += alert },
            ),
        )
        openSheet()
        // Each look opens the picker anew: a look's new configuration closes a dialog.
        for (each in Look.entries) {
            look.value = each
            reach(PilotLightCopy.TO).performClick()
            composeRule.onNodeWithContentDescription("7 o'clock", substring = true).performClick()
            composeRule.onNodeWithText("Quiet hours can’t be longer than 23 hours.").assertIsDisplayed()
            composeRule.checkAccessibility()
            if (each != Look.entries.last()) composeRule.onNodeWithText("Cancel").performClick()
        }
        composeRule.onNodeWithText("OK").assertIsNotEnabled()
        // Picking the hour moves the dial on to the minutes: back to the hours.
        composeRule.onNodeWithContentDescription("Select hour").performClick()
        composeRule.onNodeWithContentDescription("6 o'clock", substring = true).performClick()
        assertLacks("Quiet hours can’t be longer than 23 hours.")
        composeRule.onNodeWithText("OK").performClick()
        assertEquals(listOf(SleepAlert(on = true, quiet = QuietHours(at("07:30"), at("06:00")))), wanted)
    }
}
