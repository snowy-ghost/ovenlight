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
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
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
import org.junit.Assert.assertFalse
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
    private val monthly = PilotLightPlan("monthly", "$4.99", "P1M", "P1M", "month-trial")

    private fun show(state: PilotLightScreenState) = composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }

    /** [text], scrolled to where it's in the scroll: the pinned offer has nothing to scroll. */
    private fun reach(text: String) = composeRule.onNode(shows(text)).apply {
        if (hasAnyAncestor(hasScrollAction()).matches(fetchSemanticsNode())) performScrollTo()
    }

    private fun assertShows(vararg texts: String) = texts.forEach { reach(it).assertIsDisplayed() }

    private fun assertLacks(vararg texts: String) = texts.forEach { composeRule.onNode(shows(it)).assertDoesNotExist() }

    private fun inEveryLook(check: () -> Unit) = composeRule.inEveryLook(look) { check(); composeRule.checkAccessibility() }

    private val clipboard get() = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().getSystemService(android.content.ClipboardManager::class.java)

    /** [text] in the sheet open over the page, which can say the same as a row under it. */
    private fun inSheet(text: String) = composeRule.onNode(hasText(text) and hasAnyAncestor(isDialog()))

    private fun closeSheet() {
        composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)).performSemanticsAction(SemanticsActions.Dismiss)
        composeRule.waitForIdle()
    }

    private fun top(text: String) = composeRule.onNode(shows(text)).getUnclippedBoundsInRoot().top

    /** The free month's line as drawn, for a free month starting at [before] or now, as the screen starts it: a run can cross the moment its days change. */
    private fun freeMonthLine(before: java.time.ZonedDateTime) = listOf(before, java.time.ZonedDateTime.now()).map { start ->
        val (ends, cancelBy) = PilotLightCopy.freeMonthDates(start, java.time.Period.ofMonths(1))
        PilotLightCopy.freeMonth(ends.toLocalDate(), cancelBy)
    }
        .let { lines -> lines.firstOrNull { composeRule.onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() } ?: lines.first() }

    /**
     * How it works opens from its row, with Pilot Light off or on, and shows the line for the
     * owner's agent in full, under the answer that ends by introducing it, above the button that
     * copies it, which says Copied, announced, for two seconds. Nowhere else on the page offers
     * the line.
     */
    @Test
    fun testHowItWorksShowsTheAgentLineToEveryoneAndCopiesIt() {
        assertEquals(
            "An app asks Ovenlight on your computer to send one, and our servers deliver it to you and the people you share with. " +
                "Your computer sends them only while it’s awake, so a reminder for a set time needs it awake then. To add them to your apps, give your agent this line:",
            PilotLightCopy.howItWorks(freeMonth = false, cancelInPlay = true).toMap()[PilotLightCopy.HOW_NOTIFY],
        )
        var active by mutableStateOf(false)
        composeRule.setContent { Looked(look.value) { PilotLightScreen(PilotLightScreenState(active = active, boughtHere = active, plans = listOf(monthly, yearly)), onBack = {}) } }
        for (on in listOf(false, true)) {
            active = on
            composeRule.waitForIdle()
            assertLacks(PilotLightCopy.AGENT_LINE, PilotLightCopy.COPY_LINE)
            reach(PilotLightCopy.HOW_IT_WORKS).performClick()
            inEveryLook { assertShows(PilotLightCopy.AGENT_LINE, PilotLightCopy.COPY_LINE) }
            assertTrue("the line above its button", top(PilotLightCopy.AGENT_LINE) < top(PilotLightCopy.COPY_LINE))
            // Held, so Copied is seen before the clock takes it back.
            composeRule.mainClock.autoAdvance = false
            reach(PilotLightCopy.COPY_LINE).performClick()
            composeRule.mainClock.advanceTimeByFrame()
            assertEquals(PilotLightCopy.AGENT_LINE, clipboard.primaryClip?.getItemAt(0)?.text.toString())
            composeRule.onNodeWithText(PilotLightCopy.COPIED).assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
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
            closeSheet()
            assertLacks(PilotLightCopy.AGENT_LINE)
        }
    }

    /**
     * The offer's scroll: the headline and what Pilot Light does, who pays, the Missed this week
     * row with its fact, How it works, then the small print. Under it, pinned, the line that it
     * renews, with the free month's dates, and what a cancel and a refund leave, then the plans,
     * Monthly first, and Try it free. With nothing missed the
     * row goes and How it works stays. A computer that stopped says so under the reasons, before
     * who pays.
     */
    @Test
    fun testThePitchAndWhatWasMissedComeBeforeThePlans() {
        val counts = mutableStateOf(PilotLightStatus.AppCounts("recipes", missing = 2))
        val before = java.time.ZonedDateTime.now()
        composeRule.setContent {
            Looked(look.value) {
                val computers = mapOf(
                    "recipes.tail1.ts.net" to PilotLightComputer.Status(PilotLightStatus(apps = listOf(counts.value))),
                    "budget.tail1.ts.net" to PilotLightComputer.Status(PilotLightStatus(refused = true, proof = "play:earlier")),
                )
                val apps = mapOf("recipes.tail1.ts.net" to listOf("Recipes"), "budget.tail1.ts.net" to listOf("Budget"))
                PilotLightScreen(PilotLightScreenState(plans = listOf(monthly, yearly), computers = computers, appsOn = { apps.getValue(it) }), onBack = {})
            }
        }
        val fact = "recipes opened 2 times with no saved copy."
        val freeMonth = freeMonthLine(before)
        val stopped = "${PilotLightCopy.stopped(listOf("Budget"), only = false)} ${PilotLightCopy.stoppedRest(many = false, boughtHere = false)}"
        inEveryLook {
            assertShows(*PilotLightCopy.pitch.flatMap { it.toList() }.toTypedArray(), PilotLightCopy.HEADLINE, PilotLightCopy.YOU_PAY, freeMonth, fact, PilotLightCopy.FOOTNOTE, PilotLightCopy.PHONES)
        }
        assertLacks(PilotLightCopy.ON, "What if I don’t subscribe?")
        composeRule.onNodeWithText(PilotLightCopy.HEADLINE).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        val order = listOf(
            PilotLightCopy.HEADLINE, PilotLightCopy.pitch.first().first, PilotLightCopy.pitch.last().second, stopped, PilotLightCopy.YOU_PAY,
            PilotLightCopy.MISSED, PilotLightCopy.HOW_IT_WORKS, PilotLightCopy.FOOTNOTE, PilotLightCopy.PHONES,
        )
        order.zipWithNext { above, below -> assertTrue("$above above $below", top(above) < top(below)) }
        // Pinned under the scroll, in this order.
        listOf(freeMonth, PilotLightCopy.REFUND_TERMS, "Monthly", "Yearly", PilotLightCopy.TRY_FREE, PilotLightCopy.RESTORE).zipWithNext { above, below -> assertTrue("$above above $below", top(above) < top(below)) }
        // The largest text, the last look, ends the scroll with the bar: pinned at the default size.
        look.value = Look.Light
        composeRule.waitForIdle()
        for (pinned in listOf(freeMonth, PilotLightCopy.REFUND_TERMS)) composeRule.onNode(shows(pinned)).assert(!hasAnyAncestor(hasScrollAction()))
        counts.value = PilotLightStatus.AppCounts("recipes")
        composeRule.waitForIdle()
        assertLacks(PilotLightCopy.MISSED, PilotLightCopy.NOTHING_MISSED)
        assertTrue("How it works stays before the small print", top(PilotLightCopy.HOW_IT_WORKS) < top(PilotLightCopy.FOOTNOTE))
    }

    /**
     * The free month's line under the button, with its dates, in place of the line that it renews
     * while the plan picked carries a trial: the plain renew line shows for a plan without one,
     * Monthly's included while only Yearly carries one, until Yearly is picked. What a cancel and
     * a refund leave follows either, pinned. None of them shows
     * beside Play's problem, on hold, while a purchase is pending or for a subscriber. How it
     * works says how to avoid a charge only while the first plan offers a trial, and that
     * cancelling is in Google Play unless another store's purchase covers the owner.
     */
    @Test
    fun testTheFreeMonthLineShowsOnlyWhileAPlanCarriesATrial() {
        val offered = PilotLightScreenState(plans = listOf(monthly, yearly))
        var state by mutableStateOf(offered)
        val before = java.time.ZonedDateTime.now()
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        val freeMonth = freeMonthLine(before)
        fun charged(freeMonth: Boolean, cancelInPlay: Boolean = true) = PilotLightCopy.howItWorks(freeMonth, cancelInPlay).toMap().getValue("When am I charged?")
        val avoid = charged(freeMonth = true)
        val charged = charged(freeMonth = false)
        inEveryLook { assertShows(freeMonth, PilotLightCopy.REFUND_TERMS) }
        // The largest text, the last look, ends the scroll with the bar: pinned at the default size.
        look.value = Look.Light
        composeRule.waitForIdle()
        assertLacks(PilotLightCopy.RENEWS)
        reach(PilotLightCopy.HOW_IT_WORKS).performClick()
        assertShows(avoid)
        assertLacks(charged)
        closeSheet()
        val onlyYearly = PilotLightScreenState(plans = listOf(monthly.copy(trial = null), yearly))
        for ((other, renews) in listOf(
            PilotLightScreenState(plans = listOf(monthly.copy(trial = null), yearly.copy(trial = null))) to true,
            onlyYearly to true,
            offered.copy(plansProblem = BillingProblem.Offline) to false,
            offered.copy(onHold = true) to false,
            offered.copy(pending = true) to false,
            offered.copy(active = true, boughtHere = true) to false,
        )) {
            state = other
            composeRule.waitForIdle()
            composeRule.onNodeWithText("First payment on", substring = true).assertDoesNotExist()
            if (renews) assertShows(PilotLightCopy.RENEWS, PilotLightCopy.REFUND_TERMS) else assertLacks(PilotLightCopy.RENEWS, PilotLightCopy.REFUND_TERMS)
            if (renews) composeRule.onNode(shows(PilotLightCopy.REFUND_TERMS)).assert(!hasAnyAncestor(hasScrollAction()))
            reach(PilotLightCopy.HOW_IT_WORKS).performClick()
            assertShows(charged)
            assertLacks(avoid)
            closeSheet()
        }
        state = onlyYearly
        composeRule.waitForIdle()
        reach("Yearly").performClick()
        assertShows(freeMonth, PilotLightCopy.REFUND_TERMS)
        assertLacks(PilotLightCopy.RENEWS)
        // A subscriber hears how to avoid a charge only while the free month this phone bought still renews, not while Play merely shows a trial.
        for ((freeMonthRenews, answer) in listOf(true to avoid, false to charged)) {
            state = offered.copy(active = true, boughtHere = true, freeMonthRenews = freeMonthRenews)
            composeRule.waitForIdle()
            reach(PilotLightCopy.HOW_IT_WORKS).performClick()
            assertShows(answer)
            closeSheet()
        }
        state = offered.copy(active = true, boughtHere = false)
        composeRule.waitForIdle()
        reach(PilotLightCopy.HOW_IT_WORKS).performClick()
        assertShows(charged(freeMonth = false, cancelInPlay = false))
        composeRule.onNodeWithText("Google Play.", substring = true).assertDoesNotExist()
        closeSheet()
        // Before Play first answers, the purchase that covers may be another store's: no Play line yet.
        state = offered.copy(active = true, boughtHere = false, purchasesAnswered = false)
        composeRule.waitForIdle()
        reach(PilotLightCopy.HOW_IT_WORKS).performClick()
        assertShows(charged(freeMonth = false, cancelInPlay = false))
        composeRule.onNodeWithText("Google Play.", substring = true).assertDoesNotExist()
        closeSheet()
    }

    /**
     * The sentence under the button that states the renewal is set in bold, on either plan: the
     * free month's first sentence while the plan picked carries a trial, the whole renew line
     * while it doesn't. The words, as TalkBack reads them, stay as they were, and the refund line
     * after them stays in its plain weight.
     */
    @Test
    fun testTheSentenceThatStatesTheRenewalIsBold() {
        var state by mutableStateOf(PilotLightScreenState(plans = listOf(monthly, yearly)))
        val before = java.time.ZonedDateTime.now()
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        val freeMonth = freeMonthLine(before)
        for (plan in listOf("Monthly", "Yearly")) {
            reach(plan).performClick()
            assertEquals(listOf(freeMonth.substringBefore(" Cancel by ")), bold(freeMonth))
            assertEquals(emptyList<String>(), bold(PilotLightCopy.REFUND_TERMS))
        }
        state = PilotLightScreenState(plans = listOf(monthly.copy(trial = null), yearly.copy(trial = null)))
        composeRule.waitForIdle()
        for (plan in listOf("Monthly", "Yearly")) {
            reach(plan).performClick()
            assertEquals(listOf(PilotLightCopy.RENEWS), bold(PilotLightCopy.RENEWS))
            assertEquals(emptyList<String>(), bold(PilotLightCopy.REFUND_TERMS))
        }
    }

    /** The runs of the node that shows [text] set in bold. */
    private fun bold(text: String) = composeRule.onNode(shows(text)).fetchSemanticsNode().config[SemanticsProperties.Text].single().let { shown ->
        shown.spanStyles.filter { it.item.fontWeight == androidx.compose.ui.text.font.FontWeight.Bold }.map { shown.text.substring(it.start, it.end) }
    }

    /**
     * A subscriber's page has How it works as a row in place of the pitch and its headline, which
     * they already bought. Its sheet asks and answers each question, as a heading, and ends on
     * the open source line and the privacy policy.
     */
    @Test
    fun testASubscriberSeesHowItWorksInPlaceOfThePitch() {
        var policies = 0
        composeRule.setContent {
            Looked(look.value) { PilotLightScreen(PilotLightScreenState(active = true, boughtHere = true, willAutoRenew = true, computers = taken, privacyPolicy = { policies++ }), onBack = {}) }
        }
        inEveryLook {
            assertShows(PilotLightCopy.ON, PilotLightCopy.HOW_IT_WORKS)
            assertLacks(PilotLightCopy.HEADLINE, PilotLightCopy.RENEWS, PilotLightCopy.YOU_PAY, *PilotLightCopy.pitch.flatMap { it.toList() }.toTypedArray())
        }
        composeRule.onNode(hasText(PilotLightCopy.HOW_IT_WORKS) and SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button)).performClick()
        inEveryLook {
            for ((question, answer) in PilotLightCopy.howItWorks(freeMonth = false, cancelInPlay = true)) {
                inSheet(question).performScrollTo().assertIsDisplayed().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
                inSheet(answer).performScrollTo().assertIsDisplayed()
            }
            inSheet(PilotLightCopy.OPEN_SOURCE).performScrollTo().assertIsDisplayed()
        }
        inSheet(PilotLightCopy.HOW_IT_WORKS).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        assertTrue("the open source line ends it", top("What’s kept on our servers?") < top(PilotLightCopy.OPEN_SOURCE) && top(PilotLightCopy.OPEN_SOURCE) < top("Privacy policy"))
        inSheet("Privacy policy").performScrollTo().performClick()
        assertEquals(1, policies)
        closeSheet()
        assertLacks(PilotLightCopy.OPEN_SOURCE)
    }

    /**
     * The Missed this week row says the week's first fact and opens its sheet, with Pilot Light
     * off or on: the opening line, each app that missed something by its name with each count
     * on its own line, no app that missed nothing, no button, then who keeps the counts. Old
     * copies only for a subscriber. With nothing missed, a subscriber's row says so and opens
     * nothing, and the plans page has no row.
     */
    @Test
    fun testMissedThisWeekLeavesOutAppsThatMissedNothing() {
        val apps = mutableStateOf(listOf(PilotLightStatus.AppCounts("recipes", missing = 3, old = 1), PilotLightStatus.AppCounts("book-club")))
        val active = mutableStateOf(false)
        val heard = mutableStateOf(true)
        composeRule.setContent {
            Looked(look.value) {
                val computers = if (!heard.value) emptyMap() else mapOf("recipes.tail1.ts.net" to PilotLightComputer.Status(PilotLightStatus(apps = apps.value)))
                PilotLightScreen(PilotLightScreenState(active = active.value, boughtHere = active.value, plans = listOf(monthly, yearly), computers = computers), onBack = {})
            }
        }
        val old = "Opened once with a copy over a day old."
        for (on in listOf(false, true)) {
            active.value = on
            val lines = listOfNotNull("Opened 3 times with no saved copy.", old.takeIf { on })
            apps.value = listOf(PilotLightStatus.AppCounts("recipes", missing = 3, old = 1), PilotLightStatus.AppCounts("book-club"))
            composeRule.waitForIdle()
            inEveryLook { assertShows(PilotLightCopy.MISSED, "recipes opened 3 times with no saved copy.") }
            reach(PilotLightCopy.MISSED).performClick()
            inEveryLook {
                for (text in listOf(PilotLightCopy.MISSED, PilotLightCopy.MISSED_OPENING, "recipes", *lines.toTypedArray(), PilotLightCopy.missedClosing(many = false))) {
                    inSheet(text).performScrollTo().assertIsDisplayed()
                }
            }
            inSheet(PilotLightCopy.MISSED).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            assertLacks("book-club", PilotLightCopy.NOTHING_MISSED)
            fun sheetTop(text: String) = inSheet(text).getUnclippedBoundsInRoot().top
            assertTrue(sheetTop(PilotLightCopy.MISSED_OPENING) < sheetTop("recipes"))
            if (on) assertTrue("each count on its own line", sheetTop(lines[0]) < sheetTop(lines[1])) else assertLacks(old)
            assertTrue("who keeps the counts ends it", sheetTop(lines.last()) < sheetTop(PilotLightCopy.missedClosing(many = false)))
            for (text in listOf("recipes", *lines.toTypedArray())) inSheet(text).assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
            closeSheet()
            apps.value = listOf(PilotLightStatus.AppCounts("recipes"), PilotLightStatus.AppCounts("book-club"))
            composeRule.waitForIdle()
            if (on) {
                inEveryLook { assertShows(PilotLightCopy.MISSED, PilotLightCopy.NOTHING_MISSED) }
                reach(PilotLightCopy.NOTHING_MISSED).assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
            } else {
                assertLacks(PilotLightCopy.MISSED, PilotLightCopy.NOTHING_MISSED)
            }
        }
        // Nothing until some computer has answered.
        heard.value = false
        assertLacks(PilotLightCopy.MISSED)
        assertShows(PilotLightCopy.HOW_IT_WORKS)
    }

    /**
     * Missed this week names each computer above its apps only when more than one missed
     * something. The owner's computers are counted as their apps list them too, so one that
     * hasn't answered still makes the counts and the stopped line speak of computers, while a
     * remembered answer no listing names makes none. A phone that bought Pilot Light before asks
     * of no other phone.
     */
    @Test
    fun testMissedThisWeekNamesEachComputerWhenTwoMissedSomething() {
        val mac = "riley-mac.tail1.ts.net"
        val pc = "riley-pc.tail1.ts.net"
        val gone = "old-app.tail1.ts.net"
        val counts = mapOf(
            mac to PilotLightStatus(computer = "Riley’s MacBook", refused = true, proof = "play:earlier", apps = listOf(PilotLightStatus.AppCounts("budget", missing = 2))),
            pc to PilotLightStatus(apps = listOf(PilotLightStatus.AppCounts("chores", missing = 1))),
            // As the store keeps one no listing names: for coverage only.
            gone to PilotLightStatus(active = true, proof = "apple:other"),
        )
        val answered = mutableStateOf(setOf(mac, pc))
        val owned = mutableStateOf(setOf(mac, pc))
        val refusing = mutableStateOf(false)
        val bought = mutableStateOf(false)
        composeRule.setContent {
            Looked(look.value) {
                val computers = answered.value.associateWith { host ->
                    PilotLightComputer.Status(counts.getValue(host).let { if (host == pc && refusing.value) it.copy(refused = true, proof = "play:earlier") else it })
                }
                val apps = mapOf(mac to listOf("Budget"), pc to listOf("Chores"))
                PilotLightScreen(PilotLightScreenState(plans = listOf(monthly, yearly), computers = computers, owned = owned.value, appsOn = { apps[it].orEmpty() }, boughtOnPlay = bought.value), onBack = {})
            }
        }
        reach(PilotLightCopy.MISSED).performClick()
        inEveryLook { for (text in listOf("Riley’s MacBook", "The computer with Chores")) inSheet(text).performScrollTo().assertIsDisplayed() }
        fun sheetTop(text: String) = inSheet(text).getUnclippedBoundsInRoot().top
        val order = listOf(PilotLightCopy.MISSED_OPENING, "Riley’s MacBook", "budget", "The computer with Chores", "chores", PilotLightCopy.missedClosing(many = true))
        assertEquals(order, order.sortedBy { sheetTop(it) })
        for (name in listOf("Riley’s MacBook", "The computer with Chores")) inSheet(name).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        closeSheet()

        // Only the Mac answered: one computer's counts, no name over them, yet the owner has two.
        answered.value = setOf(mac)
        composeRule.waitForIdle()
        reach(PilotLightCopy.MISSED).performClick()
        inSheet(PilotLightCopy.missedClosing(many = true)).performScrollTo().assertIsDisplayed()
        inSheet("Riley’s MacBook").assertDoesNotExist()
        closeSheet()
        composeRule.onNodeWithText("Pilot Light is off for the computer with Budget.", substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(PilotLightCopy.stopped(listOf("Budget"), only = true), substring = true).assertDoesNotExist()

        // One computer listed, beside a remembered answer from an app since unpublished: that is no computer of theirs.
        owned.value = setOf(mac)
        answered.value = setOf(mac, gone)
        composeRule.waitForIdle()
        reach(PilotLightCopy.MISSED).performClick()
        inSheet(PilotLightCopy.missedClosing(many = false)).performScrollTo().assertIsDisplayed()
        closeSheet()
        composeRule.onNodeWithText(PilotLightCopy.stopped(listOf("Budget"), only = true), substring = true).performScrollTo().assertIsDisplayed()
        owned.value = setOf(mac, pc)

        // Both stopped: each is named, and why and what to do are said once for the two.
        refusing.value = true
        answered.value = setOf(mac, pc)
        composeRule.waitForIdle()
        val both = "Pilot Light is off for the computer with Budget. Pilot Light is off for the computer with Chores."
        inEveryLook { assertShows("$both ${PilotLightCopy.stoppedRest(many = true, boughtHere = false)}") }
        composeRule.onAllNodesWithText("subscription isn’t active.", substring = true).assertCountEquals(1)
        bought.value = true
        composeRule.waitForIdle()
        inEveryLook { assertShows("$both Their subscription isn’t active.") }
        composeRule.onAllNodesWithText("another phone", substring = true).assertCountEquals(0)
    }

    private val updating = "It usually updates itself within a few days, with nothing for you to do."
    private val installing = "The install command is at ovenlight.app/docs/connector."
    private val freeMonthStarts = "Your free month starts when you subscribe, not when Pilot Light does."

    /** The owner's computers by host, with the apps on each, as the plans page or the subscriber's gets them. */
    private fun owning(vararg computers: Pair<String, PilotLightComputer>, apps: Map<String, List<String>> = emptyMap(), subscribed: Boolean = false) = PilotLightScreenState(
        plans = listOf(monthly, yearly).takeUnless { subscribed }, active = subscribed, boughtHere = subscribed, manage = {},
        computers = computers.toMap(), owned = computers.map { it.first }.toSet(), appsOn = { apps[it].orEmpty() },
    )

    /** A computer that has taken a purchase, so a subscriber's page reads as on. */
    private val taken = mapOf("mac.tail1.ts.net" to PilotLightComputer.Status(PilotLightStatus(active = true, answered = java.time.Instant.now())))

    private val working = PilotLightComputer.Status(PilotLightStatus(active = true, sleepAlert = SleepAlert(on = true), answered = java.time.Instant.now()))
    private fun tooOld(updatesItself: Boolean) = PilotLightComputer.TooOld(updatesItself)
    private val refused = PilotLightComputer.Status(PilotLightStatus(refused = true, proof = "play:earlier"))

    /**
     * Each kind of computer too old for Pilot Light gets one plain line on the plans page, naming
     * no apps, opened by how many of the owner's computers it is: their only one, one of several,
     * a count, or all of them. Both kinds at once share one line, counting every computer too old.
     * Here Play offers no free month, so no line says when one starts.
     */
    @Test
    fun testThePlansPageUpdateLines() {
        val apps = mapOf("a" to listOf("Budget"), "b" to listOf("Chores"), "c" to listOf("Recipes"))
        var state by mutableStateOf(owning("a" to tooOld(true), apps = apps))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        fun lines(vararg computers: Pair<String, PilotLightComputer>): List<String> {
            state = owning(*computers, apps = apps).copy(plans = listOf(monthly, yearly).map { it.copy(trial = null) })
            composeRule.waitForIdle()
            for (name in listOf("Budget", "Chores", "Recipes")) composeRule.onNodeWithText(name, substring = true).assertDoesNotExist()
            return composeRule.onAllNodesWithText("Pilot Light starts", substring = true).fetchSemanticsNodes()
                .sortedBy { it.boundsInRoot.top }.map { read(it.config[SemanticsProperties.Text].joinToString("")) }
        }
        val updates = "Ovenlight updates there. $updating"
        val installs = "you install the latest Ovenlight there. $installing"
        assertEquals(listOf("Pilot Light starts on your computer after $updates"), lines("a" to tooOld(true)))
        inEveryLook { assertShows("Pilot Light starts on your computer after $updates") }
        assertEquals(listOf("Pilot Light starts on your computer after $installs"), lines("a" to tooOld(false)))
        assertEquals(listOf("On one of your computers, Pilot Light starts after $updates"), lines("a" to tooOld(true), "b" to working))
        assertEquals(listOf("On one of your computers, Pilot Light starts after $installs"), lines("a" to tooOld(false), "b" to working))
        assertEquals(listOf("On 2 of your computers, Pilot Light starts after $updates"), lines("a" to tooOld(true), "b" to tooOld(true), "c" to working))
        assertEquals(listOf("On 2 of your computers, Pilot Light starts after $installs"), lines("a" to tooOld(false), "b" to tooOld(false), "c" to working))
        assertEquals(listOf("On your computers, Pilot Light starts after $updates"), lines("a" to tooOld(true), "b" to tooOld(true)))
        assertEquals(listOf("On your computers, Pilot Light starts after $installs"), lines("a" to tooOld(false), "b" to tooOld(false), "c" to tooOld(false)))
        // Both kinds at once.
        val both = "Pilot Light starts after Ovenlight updates there. Not all of them update themselves, so run the install command at ovenlight.app/docs/connector on each."
        assertEquals(listOf("On your computers, $both"), lines("a" to tooOld(false), "b" to tooOld(true)))
        assertEquals(listOf("On 2 of your computers, $both"), lines("a" to tooOld(false), "b" to tooOld(true), "c" to working))
        assertEquals(listOf("On your computers, $both"), lines("a" to tooOld(true), "b" to tooOld(true), "c" to tooOld(false)))
        assertEquals(listOf("On 3 of your computers, $both"), lines("a" to tooOld(false), "b" to tooOld(true), "c" to tooOld(false), "d" to working))
        inEveryLook { assertShows("On 3 of your computers, $both") }
    }

    /**
     * While Play offers a free month and none of the owner's computers can take Pilot Light yet,
     * the plans page's update line ends by saying the free month starts with the subscription:
     * for their only computer and for all of several, in each kind and both at once. Not with no
     * free month, and not while another computer could take it.
     */
    @Test
    fun testTheUpdateLineSaysWhenTheFreeMonthStarts() {
        var state by mutableStateOf(owning("a" to tooOld(true)))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        val noFreeMonth = listOf(monthly, yearly).map { it.copy(trial = null) }
        fun line(computers: List<Pair<String, PilotLightComputer>>, plans: List<PilotLightPlan> = listOf(monthly, yearly)): String {
            state = owning(*computers.toTypedArray()).copy(plans = plans)
            composeRule.waitForIdle()
            return read(composeRule.onNode(shows("Pilot Light starts", substring = true)).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString(""))
        }
        val none = listOf(
            listOf("a" to tooOld(true)), listOf("a" to tooOld(false)),
            listOf("a" to tooOld(true), "b" to tooOld(true)), listOf("a" to tooOld(false), "b" to tooOld(false)),
            listOf("a" to tooOld(true), "b" to tooOld(false)),
        )
        for (computers in none) {
            val text = line(computers)
            assertTrue("\"$text\" ends with the free month", text.endsWith(". $freeMonthStarts"))
            assertTrue("no free month: ${line(computers, noFreeMonth)}", freeMonthStarts !in line(computers, noFreeMonth))
        }
        val canUse = listOf(
            listOf("a" to tooOld(true), "b" to working), listOf("a" to tooOld(false), "b" to working),
            listOf("a" to tooOld(true), "b" to tooOld(false), "c" to working),
            // 2 of 3, a single kind.
            listOf("a" to tooOld(true), "b" to tooOld(true), "c" to working),
        )
        for (computers in canUse) {
            assertTrue("one that can: ${line(computers)}", freeMonthStarts !in line(computers))
        }
    }

    /**
     * After subscribing, a computer too old for Pilot Light reads its kind's line in its place,
     * by its apps: up to three named, then the first two and how many more, "one of your
     * computers" with none, and "your computer" when it's the owner's only one.
     */
    @Test
    fun testTheSubscribersUpdateLineNamesTheComputer() {
        var apps by mutableStateOf(listOf("Budget"))
        var kind by mutableStateOf(true)
        composeRule.setContent {
            Looked(look.value) { PilotLightScreen(owning("a" to tooOld(kind), "b" to working, apps = mapOf("a" to apps), subscribed = true), onBack = {}) }
        }
        val waits = "after Ovenlight updates there, usually within a few days. If it takes longer, you or your agent can run the install command at ovenlight.app/docs/connector on that computer."
        for ((names, named) in listOf(
            listOf("Budget") to "the computer with Budget",
            listOf("Budget", "Chores") to "the computer with Budget and Chores",
            listOf("Budget", "Chores", "Recipes") to "the computer with Budget, Chores, and Recipes",
            listOf("Budget", "Chores", "Recipes", "Notes") to "the computer with Budget, Chores, and 2 more apps",
            listOf("Budget", "Chores", "Recipes", "Notes", "Garden", "Books", "Trips", "Pets", "Music", "Films") to "the computer with Budget, Chores, and 8 more apps",
            emptyList<String>() to "one of your computers",
        )) {
            apps = names
            composeRule.waitForIdle()
            assertShows("Pilot Light starts on $named $waits")
        }
        apps = listOf("Budget")
        inEveryLook { assertShows("Pilot Light starts on the computer with Budget $waits") }
        kind = false
        composeRule.waitForIdle()
        inEveryLook { assertShows("Pilot Light starts on the computer with Budget after you install the latest Ovenlight there. $installing") }
        // In its place, after Manage subscription, before the other computer's offline alert.
        listOf(PilotLightCopy.MANAGE, "Pilot Light starts on the computer with Budget", PilotLightCopy.SLEEP_ALERT).zipWithNext { above, below ->
            assertTrue("$above above $below", composeRule.onNodeWithText(above, substring = true).getUnclippedBoundsInRoot().top < composeRule.onNodeWithText(below, substring = true).getUnclippedBoundsInRoot().top)
        }
    }

    /**
     * Signed out of the owner's computers, which is owner mode off or on with no account, the line
     * under the title says so in place of when Pilot Light starts, and Manage subscription and
     * Request a refund stay. With owner mode off it names Settings' Use my own computers, which
     * Settings has only then.
     */
    @Test
    fun testTheSubscribersPageSaysWhenThisPhoneIsSignedOut() {
        assertTrue("owner mode off", signedOutOfComputers(ownerEnabled = false, hasNoAccount = false))
        assertTrue("owner mode on, no account", signedOutOfComputers(ownerEnabled = true, hasNoAccount = true))
        assertFalse("signed in", signedOutOfComputers(ownerEnabled = true, hasNoAccount = false))
        val asleep = PilotLightComputer.Status(PilotLightStatus(answered = java.time.Instant.now()))
        var state by mutableStateOf(owning("a" to asleep, subscribed = true).copy(looked = true, hasOrder = true, signedOut = true, ownerModeOff = true))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        val starts = PilotLightCopy.startsOnceReached(only = true)
        val ownerOff = "This phone isn’t signed in to your computers. To see them here, tap Use my own computers in Settings and sign in."
        val noAccount = "This phone isn’t signed in to your computers. Sign in to see them here."
        inEveryLook {
            assertShows(PilotLightCopy.SUBSCRIBED, ownerOff, PilotLightCopy.MANAGE, PilotLightCopy.REFUND)
            assertLacks(starts, noAccount)
        }
        assertTrue(top(PilotLightCopy.SUBSCRIBED) < top(ownerOff) && top(ownerOff) < top(PilotLightCopy.MANAGE))
        // Owner mode on with no account.
        state = state.copy(ownerModeOff = false)
        composeRule.waitForIdle()
        assertShows(noAccount)
        assertLacks(ownerOff, starts)
        state = state.copy(signedOut = false)
        composeRule.waitForIdle()
        assertShows(starts)
        assertLacks(ownerOff, noAccount)
    }

    /**
     * The subscriber's title is on once some computer has taken the purchase or is remembered on,
     * under its lit flame, and else only that they're subscribed, under it unlit, which TalkBack
     * reads as the heading. Under that title, once the look is over, when it starts: never while
     * still looking, nor when every computer needs the update, whose lines show there instead, nor
     * beside a computer that refused the purchase, whose line says what happened. With no computer
     * known, it speaks of each. As the computer takes it, its offline alert takes the line's place
     * in the same frame, so Missed this week moves once.
     */
    /** TalkBack says the title as it turns from subscribed to on, and the pending line as it shows. */
    @Test
    fun testThePilotLightTitleIsSaidAsItChanges() {
        val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        var state by mutableStateOf(PilotLightScreenState(plans = listOf(monthly, yearly), pending = true))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        composeRule.onNodeWithText(PilotLightCopy.PENDING).assert(polite)
        state = owning("a" to PilotLightComputer.Status(PilotLightStatus(answered = java.time.Instant.now())), subscribed = true)
        composeRule.onNodeWithText(PilotLightCopy.SUBSCRIBED).assert(polite)
        state = PilotLightScreenState(active = true, boughtHere = true, willAutoRenew = true, computers = taken)
        composeRule.onNodeWithText(PilotLightCopy.ON).assert(polite)
    }

    @Test
    fun testTheLineUnderYoureSubscribedWaitsForTheLook() {
        val asleep = PilotLightComputer.Status(PilotLightStatus(answered = java.time.Instant.now()))
        var state by mutableStateOf(owning("a" to asleep, subscribed = true).copy(looking = true))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        val one = PilotLightCopy.startsOnceReached(only = true)
        val each = PilotLightCopy.startsOnceReached(only = false)
        inEveryLook {
            assertShows(PilotLightCopy.SUBSCRIBED)
            assertLacks(PilotLightCopy.ON, one, each)
        }
        composeRule.onNodeWithText(PilotLightCopy.SUBSCRIBED).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        // The look is over, and the computer didn't take it: asleep, say.
        state = state.copy(looking = false, looked = true)
        composeRule.waitForIdle()
        inEveryLook { assertShows(PilotLightCopy.SUBSCRIBED, one) }
        assertTrue(top(PilotLightCopy.SUBSCRIBED) < top(one) && top(one) < top(PilotLightCopy.MANAGE))
        state = owning("a" to asleep, "b" to tooOld(true), subscribed = true).copy(looked = true)
        composeRule.waitForIdle()
        assertShows(each)
        state = owning(subscribed = true).copy(looked = true)
        composeRule.waitForIdle()
        assertShows(each)
        // It reached a computer, which refused the purchase.
        val refused = PilotLightComputer.Status(PilotLightStatus(refused = true, proof = "play:t1", answered = java.time.Instant.now()))
        state = owning("a" to refused, "b" to asleep, subscribed = true).copy(looked = true)
        composeRule.waitForIdle()
        assertShows(PilotLightCopy.SUBSCRIBED)
        assertLacks(one, each)
        // Every computer needs the update: its line in that place.
        state = owning("a" to tooOld(true), subscribed = true).copy(looked = true)
        composeRule.waitForIdle()
        assertShows(PilotLightCopy.SUBSCRIBED)
        composeRule.onNodeWithText("Pilot Light starts on your computer after Ovenlight updates there", substring = true).assertIsDisplayed()
        assertLacks(one, each)
        // Taken, or remembered on: on, under the lit flame, with nothing to wait for.
        state = owning("a" to working, subscribed = true).copy(looked = true)
        composeRule.waitForIdle()
        inEveryLook {
            assertShows(PilotLightCopy.ON)
            assertLacks(PilotLightCopy.SUBSCRIBED, one, each)
        }
        composeRule.onNodeWithText(PilotLightCopy.ON).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))

        state = owning("a" to asleep, subscribed = true).copy(looked = true)
        composeRule.waitForIdle()
        val missed = top(PilotLightCopy.MISSED)
        composeRule.mainClock.autoAdvance = false
        state = owning("a" to working, subscribed = true).copy(looked = true)
        // Frame by frame for half a second.
        val series = listOf(missed) + (1..30).map { composeRule.mainClock.advanceTimeByFrame(); top(PilotLightCopy.MISSED) }
        composeRule.mainClock.autoAdvance = true
        assertEquals("Missed this week moves once: $series", 1, series.zipWithNext().count { (above, below) -> above != below })
        assertShows(PilotLightCopy.SLEEP_ALERT)
    }

    /** A needs-installing line's ovenlight.app/docs/connector opens the connector's page, as the page's other links open. */
    @Test
    fun testTheInstallCommandsAddressOpens() {
        var opened = 0
        show(owning("a" to tooOld(false)).copy(openDocs = { opened++ }))
        val text = composeRule.onNode(shows(installing, substring = true)).fetchSemanticsNode().config[SemanticsProperties.Text].single()
        val link = text.getLinkAnnotations(0, text.length).single()
        assertEquals(PilotLightCopy.DOCS, read(text.substring(link.start, link.end)))
        assertEquals("kept whole on one line", "ovenlight.app/\u2060docs/\u2060connector", text.substring(link.start, link.end))
        val url = link.item as androidx.compose.ui.text.LinkAnnotation.Url
        assertEquals(AppLinks.connectorDocs.toString(), url.url)
        url.linkInteractionListener!!.onClick(url)
        assertEquals(1, opened)
    }

    /**
     * While no computer of the owner's can use Pilot Light yet, the lines saying when it starts sit
     * right under "You’re subscribed", where notifications turned off would show, each once. Once
     * one computer has it, the title is on and each line goes back to its computer's place.
     */
    @Test
    fun testUpdateLinesSitUnderTheHeaderWhenEveryComputerNeedsOne() {
        var state by mutableStateOf(owning("a" to tooOld(true), apps = mapOf("a" to listOf("Budget")), subscribed = true).copy(notificationsOff = true))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        val only = "Pilot Light starts on your computer after Ovenlight updates there, usually within a few days. If it takes longer, you or your agent can run the install command at ovenlight.app/docs/connector."
        inEveryLook { assertShows(only) }
        listOf(PilotLightCopy.SUBSCRIBED, only, PilotLightCopy.NOTIFICATIONS_OFF, PilotLightCopy.MANAGE).zipWithNext { above, below -> assertTrue("$above above $below", top(above) < top(below)) }
        composeRule.onAllNodesWithText("Pilot Light starts", substring = true).assertCountEquals(1)

        val budget = "Pilot Light starts on the computer with Budget after Ovenlight updates there, usually within a few days. If it takes longer, you or your agent can run the install command at ovenlight.app/docs/connector on that computer."
        val chores = "Pilot Light starts on the computer with Chores after you install the latest Ovenlight there. $installing"
        val apps = mapOf("a" to listOf("Budget"), "b" to listOf("Chores"))
        state = owning("a" to tooOld(true), "b" to tooOld(false), apps = apps, subscribed = true)
        composeRule.waitForIdle()
        inEveryLook { assertShows(budget, chores) }
        listOf(PilotLightCopy.SUBSCRIBED, budget, chores, PilotLightCopy.MANAGE).zipWithNext { above, below -> assertTrue("$above above $below", top(above) < top(below)) }
        composeRule.onAllNodesWithText("Pilot Light starts", substring = true).assertCountEquals(2)

        // One computer can: each line is in its place, after Manage subscription.
        state = owning("a" to tooOld(true), "b" to tooOld(false), "c" to working, apps = apps, subscribed = true)
        composeRule.waitForIdle()
        listOf(PilotLightCopy.MANAGE, budget, chores, PilotLightCopy.SLEEP_ALERT).zipWithNext { above, below -> assertTrue("$above above $below", top(above) < top(below)) }
        composeRule.onAllNodesWithText("Pilot Light starts", substring = true).assertCountEquals(2)
        // A computer listed that hasn't answered yet may be one that can.
        state = owning("a" to tooOld(true), apps = apps, subscribed = true).let { it.copy(owned = it.owned + "b") }
        composeRule.waitForIdle()
        assertTrue(top(PilotLightCopy.MANAGE) < top(budget))
    }

    /**
     * On the plans page, what holds Pilot Light back on a computer comes under the reasons, before
     * who pays: the stopped line, then any other warning. A computer too old for Pilot
     * Light says so at the end instead.
     */
    @Test
    fun testComputerLinesSitUnderTheHeadline() {
        val now = java.time.Instant.now()
        val paused = PilotLightStatus.decode("""{"active": true, "mailboxHeldUntil": "${now.plus(java.time.Duration.ofDays(2))}", "mailboxHeldFor": "rate_limited", "apps": []}""".toByteArray())
        show(
            owning(
                "a" to refused, "c" to PilotLightComputer.Status(paused), "d" to working,
                apps = mapOf("a" to listOf("Budget"), "c" to listOf("Recipes")),
            ),
        )
        val stopped = "${PilotLightCopy.stopped(listOf("Budget"), only = false)} ${PilotLightCopy.stoppedRest(many = false, boughtHere = false)}"
        val held = composeRule.onNodeWithText("The computer with Recipes won’t send new copies", substring = true)
        inEveryLook { assertShows(stopped) }
        val order = listOf(top(PilotLightCopy.HEADLINE), top(PilotLightCopy.pitch.last().second), top(stopped), held.getUnclippedBoundsInRoot().top, top(PilotLightCopy.YOU_PAY))
        assertEquals(order.sorted(), order)
    }

    /**
     * A computer that needs an Ovenlight update says so at the end of the plans page, under the
     * card with Missed this week and How it works, or How it works alone with nothing missed, and
     * above the small print. Nothing above that card moves for it.
     */
    @Test
    fun testThePlansUpdateLineSitsUnderMissedThisWeek() {
        val counts = PilotLightStatus.AppCounts("recipes", missing = 2)
        var state by mutableStateOf(owning(apps = mapOf("a" to listOf("Budget"))))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        val above = listOf(PilotLightCopy.HEADLINE, PilotLightCopy.pitch.first().first, PilotLightCopy.YOU_PAY)
        val plain = above.map { top(it) }
        val update = "Pilot Light starts on your computer after Ovenlight updates there. $updating $freeMonthStarts"
        state = owning("a" to tooOld(true), apps = mapOf("a" to listOf("Budget")))
        composeRule.waitForIdle()
        assertEquals("nothing above the card moves", plain, above.map { top(it) })
        assertLacks(PilotLightCopy.MISSED)
        listOf(PilotLightCopy.YOU_PAY, PilotLightCopy.HOW_IT_WORKS, update, PilotLightCopy.FOOTNOTE, PilotLightCopy.PHONES).zipWithNext { upper, lower -> assertTrue("$upper above $lower", top(upper) < top(lower)) }
        inEveryLook { assertShows(update) }

        // With a missed fact, the card holds Missed this week too, and the line is under both rows.
        val oneOf = "On one of your computers, Pilot Light starts after Ovenlight updates there. $updating"
        state = owning("a" to tooOld(true), "b" to PilotLightComputer.Status(PilotLightStatus(apps = listOf(counts))), apps = mapOf("a" to listOf("Budget"), "b" to listOf("Recipes")))
        composeRule.waitForIdle()
        listOf(PilotLightCopy.YOU_PAY, PilotLightCopy.MISSED, PilotLightCopy.HOW_IT_WORKS, oneOf, PilotLightCopy.FOOTNOTE).zipWithNext { upper, lower -> assertTrue("$upper above $lower", top(upper) < top(lower)) }
        inEveryLook { assertShows(oneOf, PilotLightCopy.MISSED) }
    }

    /**
     * A computer that stopped and one that needs an update, together: the stopped line under the
     * reasons, before who pays, and the update line under How it works, each in its own place.
     */
    @Test
    fun testAStoppedLineAndAnUpdateLineEachKeepTheirPlace() {
        show(owning("a" to refused, "b" to tooOld(false), apps = mapOf("a" to listOf("Budget"), "b" to listOf("Chores"))))
        val stopped = "${PilotLightCopy.stopped(listOf("Budget"), only = false)} ${PilotLightCopy.stoppedRest(many = false, boughtHere = false)}"
        val update = "On one of your computers, Pilot Light starts after you install the latest Ovenlight there. $installing"
        inEveryLook { assertShows(stopped, update) }
        composeRule.onAllNodesWithText("Pilot Light is off", substring = true).assertCountEquals(1)
        composeRule.onAllNodesWithText("Pilot Light starts", substring = true).assertCountEquals(1)
        listOf(PilotLightCopy.HEADLINE, PilotLightCopy.pitch.first().first, stopped, PilotLightCopy.YOU_PAY, PilotLightCopy.HOW_IT_WORKS, update, PilotLightCopy.FOOTNOTE)
            .zipWithNext { upper, lower -> assertTrue("$upper above $lower", top(upper) < top(lower)) }
    }

    /**
     * A line that arrives after the page opened first makes its room, sliding what follows down
     * over about 0.3 s, then fades in. Under the reasons, who pays slides and the reasons never
     * move. Above the small print, the small print slides and who pays stays. A line there when
     * the page opens shows at once. The computers are still being read throughout, so only the
     * line arriving moves what follows.
     */
    @Test
    fun testArrivingLinesMakeRoomThenFadeIn() {
        val apps = mapOf("a" to listOf("Budget"), "b" to listOf("Chores"))
        val reading = owning(apps = apps).copy(owned = setOf("a", "b"), looking = true)
        var state by mutableStateOf(reading)
        var opened by mutableStateOf(0)
        composeRule.setContent { Looked(look.value) { androidx.compose.runtime.key(opened) { PilotLightScreen(state, onBack = {}) } } }
        val reason = PilotLightCopy.pitch.first().first
        val headline = top(PilotLightCopy.HEADLINE)
        fun slides(text: String, change: () -> Unit): androidx.compose.ui.unit.Dp {
            val before = top(text)
            composeRule.mainClock.autoAdvance = false
            change()
            // Every 50 ms for a second: down step by step, never back up.
            val series = (1..20).map { composeRule.mainClock.advanceTimeBy(50); top(text) }
            val after = series.last()
            assertTrue("$text slides: $before then $series", before < after && series.zipWithNext().all { (a, b) -> a <= b } && series.count { it > before && it < after } >= 2)
            composeRule.mainClock.autoAdvance = true
            return after
        }
        val reasonAt = top(reason)
        val payAt = slides(PilotLightCopy.YOU_PAY) { state = owning("a" to refused, apps = apps).copy(owned = setOf("a", "b"), looking = true) }
        assertEquals(headline, top(PilotLightCopy.HEADLINE))
        assertEquals(reasonAt, top(reason))
        // TalkBack says a line that arrives, and not one there at the open.
        val stopped = "${PilotLightCopy.stopped(listOf("Budget"), only = false)} ${PilotLightCopy.stoppedRest(many = false, boughtHere = false)}"
        composeRule.onNode(shows(stopped)).assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        val printAt = slides(PilotLightCopy.FOOTNOTE) { state = owning("a" to refused, "b" to tooOld(true), apps = apps).copy(looking = true) }
        assertEquals(payAt, top(PilotLightCopy.YOU_PAY))

        // Opened again with both lines already known: in place from the first frame.
        composeRule.mainClock.autoAdvance = false
        opened++
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(payAt, top(PilotLightCopy.YOU_PAY))
        assertEquals(printAt, top(PilotLightCopy.FOOTNOTE))
        composeRule.mainClock.autoAdvance = true
        assertShows(stopped, "On one of your computers, Pilot Light starts after Ovenlight updates there. $updating")
        composeRule.onNode(shows(stopped)).assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
    }

    /** The line that the computers are still being read sits under the reasons, above who pays, so nothing above it moves as it comes and goes. */
    @Test
    fun testTheLookingLineSitsAboveWhoPays() {
        var state by mutableStateOf(PilotLightScreenState(plans = listOf(monthly, yearly), looking = true))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        val looking = ConnectionCopy.lookingFor(owner = null)
        inEveryLook { assertShows(looking) }
        val above = listOf(top(PilotLightCopy.HEADLINE), top(PilotLightCopy.pitch.last().first))
        assertTrue(above.last() < top(looking) && top(looking) < top(PilotLightCopy.YOU_PAY))
        state = state.copy(looking = false)
        composeRule.waitForIdle()
        assertLacks(looking)
        assertEquals(above, listOf(top(PilotLightCopy.HEADLINE), top(PilotLightCopy.pitch.last().first)))
    }

    /**
     * Android: the subscriber's Manage subscription row says, as its second line, that Google Play
     * shows the plan and its dates, which the phone can't. The plans page's button doesn't.
     */
    @Test
    fun testManageSubscriptionSaysPlayShowsThePlanAndDate() {
        var state by mutableStateOf(PilotLightScreenState(active = true, boughtHere = true, willAutoRenew = true, manage = {}))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        inEveryLook { assertShows(PilotLightCopy.MANAGE_DETAIL) }
        composeRule.onNode(hasText(PilotLightCopy.MANAGE) and hasText(PilotLightCopy.MANAGE_DETAIL)).assertHasClickAction()
        state = PilotLightScreenState(plans = listOf(monthly, yearly), boughtOnPlay = true, manage = {})
        composeRule.waitForIdle()
        assertShows(PilotLightCopy.MANAGE)
        assertLacks(PilotLightCopy.MANAGE_DETAIL)
    }

    /** A subscriber sees that Pilot Light is on and their computers before what was missed; anyone else sees what it does first. */
    @Test
    fun testASubscriberSeesStatusBeforeThePitch() {
        val active = mutableStateOf(false)
        composeRule.setContent {
            Looked(look.value) {
                val computers = mapOf("recipes.tail1.ts.net" to PilotLightComputer.Status(PilotLightStatus(sleepAlert = SleepAlert(on = true), apps = listOf(PilotLightStatus.AppCounts("recipes", missing = 2)))))
                PilotLightScreen(PilotLightScreenState(active = active.value, plans = listOf(monthly, yearly), computers = computers), onBack = {})
            }
        }
        // Where each sits in the scrolling page, past the screen's edge too.
        assertTrue(top(PilotLightCopy.HEADLINE) < top(PilotLightCopy.MISSED))
        assertTrue(top(PilotLightCopy.MISSED) < top(PilotLightCopy.FOOTNOTE))
        active.value = true
        composeRule.waitForIdle()
        // Bought here, and the computer hasn't taken it yet.
        assertTrue(top(PilotLightCopy.SUBSCRIBED) < top(PilotLightCopy.SLEEP_ALERT))
        assertTrue(top(PilotLightCopy.SLEEP_ALERT) < top(PilotLightCopy.MISSED))
        assertTrue(top(PilotLightCopy.MISSED) < top(PilotLightCopy.HOW_IT_WORKS))
    }

    /**
     * Back from Play's page, where a cancel turns renewal off, the screen asks Play again; opening it already did.
     * On Android it asks as the app does on its own, never as the person's Restore, which may raise the notification question.
     */
    @Test
    fun testComingBackToTheScreenAsksPlayAgain() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle get() = registry
        }
        var restored = 0
        var startedByThePerson = 0
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                Looked(look.value) {
                    PilotLightScreen(PilotLightScreenState(active = true, boughtHere = true, restore = { startedByThePerson++ }, askPlayAgain = { restored++ }), onBack = {})
                }
            }
        }
        composeRule.runOnIdle { assertEquals(0, restored) }
        composeRule.runOnIdle {
            owner.registry.currentState = Lifecycle.State.STARTED
            owner.registry.currentState = Lifecycle.State.RESUMED
        }
        composeRule.runOnIdle { assertEquals(1, restored) }
        composeRule.runOnIdle { assertEquals(0, startedByThePerson) }
    }

    /**
     * A subscriber's screen opens on its status: "Pilot Light is on" as a heading, then Manage
     * subscription as a row, then the offline alert, then what was missed and how it works.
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
        assertTrue(top(PilotLightCopy.ON) < top(PilotLightCopy.MANAGE))
        assertTrue(top(PilotLightCopy.MANAGE) < top(PilotLightCopy.SLEEP_ALERT))
        assertTrue(top(PilotLightCopy.SLEEP_ALERT) < top(PilotLightCopy.MISSED))
        assertTrue(top(PilotLightCopy.MISSED) < top(PilotLightCopy.HOW_IT_WORKS))
        reach(PilotLightCopy.MANAGE).performClick()
        assertEquals(1, managed)
    }

    /**
     * Request a refund shows right under Manage subscription, with no scroll before it, for this
     * account's purchase once Play named its order, and asks first: Keep subscription changes
     * nothing, and beside another purchase that covers, it says Pilot Light stays on. What a
     * request said comes back in a dialog, over the plans too once they show, and
     * one the relay hands to us has Contact us. Never for another store's purchase, one Play
     * named no order for, a pending one or beside the plans.
     */
    @Test
    fun testARefundIsOfferedOnlyForAPurchaseHereAndAsksFirst() {
        var said: String? = null
        var refunds = 0
        var helps = 0
        var holding = false
        // What the store holds for the screen: a request out, and its answer until shown.
        var refunding by mutableStateOf(false)
        var answer by mutableStateOf<String?>(null)
        val here = PilotLightScreenState(active = true, boughtHere = true, hasOrder = true, computers = taken, refundHelp = { helps++; null })
        var state by mutableStateOf(here)
        composeRule.setContent {
            Looked(look.value) {
                PilotLightScreen(
                    state.copy(refund = { refunds++; if (holding) refunding = true else answer = said }, refunding = refunding, refundSaid = answer, refundShown = { answer = null }),
                    onBack = {},
                )
            }
        }
        inEveryLook { assertShows(PilotLightCopy.ON, PilotLightCopy.MANAGE, PilotLightCopy.REFUND) }
        composeRule.onNodeWithText(PilotLightCopy.REFUND).assertIsDisplayed()
        assertTrue(top(PilotLightCopy.MANAGE) < top(PilotLightCopy.REFUND))
        val asks = "${PilotLightCopy.REFUND_CONFIRM} ${PilotLightCopy.REFUND_NOTHING} ${PilotLightCopy.REFUND_AGAIN}"
        composeRule.onNodeWithText(PilotLightCopy.REFUND).performClick()
        inEveryLook { assertShows(PilotLightCopy.REFUND_TITLE, asks, PilotLightCopy.REFUND_YES, PilotLightCopy.REFUND_KEEP) }
        composeRule.onNodeWithText(PilotLightCopy.REFUND_KEEP).performClick()
        assertLacks(asks)
        assertEquals(0, refunds)
        // Beside another purchase that covers the owner, the question says Pilot Light stays on, with the same buttons.
        state = here.copy(coveredBesideThisPhone = true)
        composeRule.onNodeWithText(PilotLightCopy.REFUND).performClick()
        inEveryLook { assertShows(PilotLightCopy.REFUND_TITLE, PilotLightCopy.REFUND_CONFIRM_BESIDE, PilotLightCopy.REFUND_YES, PilotLightCopy.REFUND_KEEP) }
        assertLacks(asks)
        composeRule.onNodeWithText(PilotLightCopy.REFUND_KEEP).performClick()
        state = here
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
        // While a request is out the row stays a button, read as disabled, until its answer.
        holding = true
        ask()
        composeRule.onNodeWithText(PilotLightCopy.REFUND).assertHasClickAction().assertIsNotEnabled()
        holding = false
        refunding = false
        answer = PilotLightCopy.REFUND_DONE
        composeRule.onNodeWithText("OK").performClick()
        composeRule.onNodeWithText(PilotLightCopy.REFUND).assertIsEnabled()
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
            PilotLightScreenState(boughtOnPlay = true, plans = plans),
        )) {
            state = other
            composeRule.waitForIdle()
            assertLacks(PilotLightCopy.REFUND)
        }
    }

    /**
     * A refund's answer that comes while the page is away, taken off the screen by Back or by the
     * lock, which removes the content and composes it again, shows once the page is back: the
     * answer is the store's, not the page's (see [PilotLightStore.refundSaid]).
     */
    @Test
    fun testARefundAnswerShowsAfterThePageComesBack() {
        var composed by mutableStateOf(true)
        var refunding by mutableStateOf(false)
        var answer by mutableStateOf<String?>(null)
        val here = PilotLightScreenState(active = true, boughtHere = true, hasOrder = true, computers = taken)
        composeRule.setContent {
            if (composed) {
                Looked(look.value) {
                    PilotLightScreen(here.copy(refund = { refunding = true }, refunding = refunding, refundSaid = answer, refundShown = { answer = null }), onBack = {})
                }
            }
        }
        composeRule.onNodeWithText(PilotLightCopy.REFUND).performClick()
        composeRule.onNodeWithText(PilotLightCopy.REFUND_YES).performClick()
        composed = false
        composeRule.waitForIdle()
        refunding = false
        answer = PilotLightCopy.REFUND_DONE
        composeRule.waitForIdle()
        composed = true
        composeRule.onNode(hasText(PilotLightCopy.REFUND_DONE) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        composeRule.onNodeWithText("OK").performClick()
        assertLacks(PilotLightCopy.REFUND_DONE)
        assertNull(answer)
    }

    /**
     * A computer still holding the purchase a refund here just ended raises no warning over the
     * plans: the owner ended it a moment ago. One refusing any other purchase still does, as does
     * that one at a later launch, which holds no mark.
     */
    @Test
    fun testAPurchaseEndedHereRaisesNoWarning() {
        val refused = PilotLightComputer.Status(PilotLightStatus(refused = true, proof = "play:t1"))
        val ended = PilotLightScreenState(plans = listOf(yearly, monthly), computers = mapOf("a.tail1.ts.net" to refused), appsOn = { listOf("Recipes") }, ended = setOf("play:t1"))
        var state by mutableStateOf(ended)
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        val warning = "${PilotLightCopy.stopped(listOf("Recipes"), only = true)} ${PilotLightCopy.stoppedRest(many = false, boughtHere = false)}"
        inEveryLook { assertShows("Yearly") }
        assertLacks(warning)
        for (other in listOf(ended.copy(ended = setOf("play:t0")), ended.copy(ended = emptySet()))) {
            state = other
            composeRule.waitForIdle()
            assertShows(warning)
        }
    }

    /**
     * A computer the relay refused for its subscription's limit says so in the stopped line's
     * second sentence, with no question about another phone whether this one bought or not, and
     * "Their" for several. Support's closing says so and how to add the computers, on the plans and
     * in a covering phone's row. Refused for different reasons, each reason follows the last computer
     * refused for it.
     */
    @Test
    fun testAComputerPastItsSubscriptionsLimitSaysSo() {
        fun refused(reason: PilotLightStatus.RefusedFor?) = PilotLightComputer.Status(PilotLightStatus(refused = true, refusedFor = reason, proof = "play:earlier"))
        val full = refused(PilotLightStatus.RefusedFor.TooManyConnectors)
        val closed = refused(PilotLightStatus.RefusedFor.Closed)
        val ended = refused(null)
        val apps = mapOf("a.ts.net" to "Budget", "b.ts.net" to "Chores", "c.ts.net" to "Recipes", "d.ts.net" to "Todos")
        var state by mutableStateOf(PilotLightScreenState(plans = listOf(monthly, yearly)))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        fun page(vararg computers: Pair<String, PilotLightComputer>, bought: Boolean = false) {
            state = PilotLightScreenState(plans = listOf(monthly, yearly), computers = mapOf(*computers), owned = computers.map { it.first }.toSet(), appsOn = { listOfNotNull(apps[it]) }, boughtOnPlay = bought)
            composeRule.waitForIdle()
        }
        val limit = "subscription already covers 10 other computers. A place frees up 30 days after one of them stops using it."
        val notActive = "Its subscription isn’t active. Subscribed on another phone? Open Ovenlight there."
        val closedOne = "Support closed its subscription to all but the computers it named. To add this one, tap Contact us in Settings and send the code that ovenlight pilot-light shows on it."
        val closedSeveral = "Support closed their subscription to all but the computers it named. To add them, tap Contact us in Settings and send the codes that ovenlight pilot-light shows on them."
        for (bought in listOf(false, true)) {
            page("a.ts.net" to full, bought = bought)
            inEveryLook { assertShows("Pilot Light is off for your computer. Its $limit") }
            page("a.ts.net" to closed, bought = bought)
            assertShows("Pilot Light is off for your computer. $closedOne")
        }
        page("a.ts.net" to ended)
        assertShows("Pilot Light is off for your computer. $notActive")
        page("a.ts.net" to full, "b.ts.net" to full)
        assertShows("Pilot Light is off for the computer with Budget. Pilot Light is off for the computer with Chores. Their $limit")
        page("a.ts.net" to closed, "b.ts.net" to closed, bought = true)
        assertShows("Pilot Light is off for the computer with Budget. Pilot Light is off for the computer with Chores. $closedSeveral")
        page("a.ts.net" to full, "b.ts.net" to closed, "c.ts.net" to ended, "d.ts.net" to full)
        assertShows(
            "Pilot Light is off for the computer with Recipes. $notActive Pilot Light is off for the computer with Budget. " +
                "Pilot Light is off for the computer with Todos. Their $limit Pilot Light is off for the computer with Chores. $closedOne",
        )
        // A covering phone's row for the computer says the same.
        assertEquals("Pilot Light is off for the computer with Budget. $closedOne", PilotLightCopy.warning(closed.status, listOf("Budget"), only = false, now = java.time.Instant.now(), phoneOffset = 0, is24Hour = false))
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

    /**
     * This account's subscription on hold or paused: the line that it is, so Pilot Light is off,
     * Manage subscription as a filled button, Restore subscription and the privacy policy, then
     * the Missed this week row when something was missed, and How it works. No pitch, no plans,
     * and no computer's warning.
     */
    @Test
    fun testAHeldSubscriptionAsksToFixThePaymentInPlaceOfThePlans() {
        var managed = 0
        val refused = PilotLightComputer.Status(PilotLightStatus(refused = true, proof = "play:earlier", apps = listOf(PilotLightStatus.AppCounts("recipes", refused = 3))))
        val held = PilotLightScreenState(onHold = true, plans = listOf(monthly, yearly), manage = { managed++ })
        var state by mutableStateOf(held)
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        inEveryLook {
            assertShows(PilotLightCopy.ON_HOLD, PilotLightCopy.MANAGE, PilotLightCopy.RESTORE, "Privacy policy", PilotLightCopy.HOW_IT_WORKS)
            assertLacks(
                "Monthly", "Yearly", PilotLightCopy.TRY_FREE, PilotLightCopy.SUBSCRIBE, PilotLightCopy.ON, ConnectionCopy.lookingFor(owner = null),
                PilotLightCopy.HEADLINE, PilotLightCopy.YOU_PAY, PilotLightCopy.MISSED, PilotLightCopy.MANAGE_DETAIL,
            )
        }
        reach(PilotLightCopy.MANAGE).assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button)).performClick()
        assertEquals(1, managed)
        state = held.copy(computers = mapOf("recipes.tail1.ts.net" to refused))
        val fact = "recipes had 3 notifications with no server to deliver them."
        inEveryLook { assertShows(fact) }
        // The stopped line's lead, which no line of the held page shares.
        composeRule.onNodeWithText("Pilot Light is off for", substring = true).assertDoesNotExist()
        listOf(PilotLightCopy.ON_HOLD, PilotLightCopy.MANAGE, PilotLightCopy.RESTORE, PilotLightCopy.MISSED, PilotLightCopy.HOW_IT_WORKS).zipWithNext { above, below ->
            assertTrue("$above above $below", top(above) < top(below))
        }
    }

    /**
     * Held here, but another store's purchase on one of the owner's computers covers: it reads as
     * on, with the line that the held one can be cancelled, and Manage for it with no line under
     * it. Not that the other store manages it, which would point a third way.
     */
    @Test
    fun testAHeldSubscriptionReadsAsOnWhileAnotherStoreCovers() {
        show(PilotLightScreenState(onHold = true, active = true, boughtOnPlay = true, notificationsOff = true, plans = listOf(yearly, monthly), computers = taken))
        inEveryLook {
            assertShows(PilotLightCopy.ON, PilotLightCopy.ON_HOLD_COVERED, PilotLightCopy.NOTIFICATIONS_OFF, PilotLightCopy.MANAGE)
            assertLacks(PilotLightCopy.ON_HOLD, PilotLightCopy.MANAGED_ELSEWHERE, PilotLightCopy.MANAGE_DETAIL, "Yearly", PilotLightCopy.SUBSCRIBE)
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

    /**
     * On through another store's purchase on one of the owner's computers: no offer, and no
     * Manage, which would open Play's page. The line that another store manages it waits for
     * Play's first answer about this account's purchases, since the computer's may be this phone's.
     */
    @Test
    fun testAnotherStoresPurchaseIsOnWithNoManage() {
        var state by mutableStateOf(PilotLightScreenState(active = true, boughtHere = false, purchasesAnswered = false, plans = listOf(yearly, monthly), computers = taken))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        assertShows(PilotLightCopy.ON)
        assertLacks(PilotLightCopy.MANAGED_ELSEWHERE)
        state = state.copy(purchasesAnswered = true)
        inEveryLook {
            assertShows(PilotLightCopy.ON, PilotLightCopy.MANAGED_ELSEWHERE)
            assertLacks(PilotLightCopy.MANAGE, PilotLightCopy.TRY_FREE, PilotLightCopy.SUBSCRIBE, "Yearly")
        }
    }

    /** A subscriber who bought on this phone sees no store: no plans, no Subscribe, no Restore subscription, just as one a computer covers. */
    @Test
    fun testASubscriberWhoBoughtHereSeesNoStore() {
        val boughtHere = PilotLightScreenState(active = true, boughtHere = true, plans = listOf(yearly, monthly), computers = taken)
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
        show(PilotLightScreenState(active = true, boughtHere = true, twoSubscriptions = true, looking = true, plans = listOf(yearly, monthly), computers = taken))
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

    /** Android only: the plans' problem is said as it shows, so what Try again found is heard. */
    @Test
    fun testThePlansProblemIsSaidAsItShows() {
        val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        var state by mutableStateOf(PilotLightScreenState())
        composeRule.setContent { PilotLightScreen(state, onBack = {}) }
        state = PilotLightScreenState(plansProblem = BillingProblem.Failed)
        composeRule.onNode(shows(PilotLightCopy.PLANS_FAILED)).assert(polite)
        state = PilotLightScreenState(plansProblem = BillingProblem.Offline)
        composeRule.onNode(shows(BillingProblem.Offline.message)).assert(polite)
    }

    /**
     * Android only, where the refund is Ovenlight's own (the iPhone's is Apple's sheet): Refund
     * asks for the screen lock again first, as the other owner actions do, titled Request a
     * refund. A canceled prompt requests nothing and shows nothing new.
     */
    @Test
    fun testARefundAsksForTheScreenLockFirst() {
        val asked = mutableListOf<String>()
        var confirmed = false
        var refunds = 0
        composeRule.setContent {
            PilotLightScreen(
                PilotLightScreenState(active = true, boughtHere = true, hasOrder = true, computers = taken, refund = { refunds++ }, confirm = { asked += it; confirmed }),
                onBack = {},
            )
        }
        fun ask() {
            composeRule.onNodeWithText(PilotLightCopy.REFUND).performClick()
            composeRule.onNodeWithText(PilotLightCopy.REFUND_YES).performClick()
            composeRule.waitForIdle()
        }
        ask()
        assertEquals(listOf(PilotLightCopy.REFUND), asked)
        assertEquals("canceled: no request", 0, refunds)
        composeRule.onNode(isDialog()).assertDoesNotExist()
        assertShows(PilotLightCopy.ON, PilotLightCopy.MANAGE, PilotLightCopy.REFUND)
        confirmed = true
        ask()
        assertEquals(2, asked.size)
        assertEquals(1, refunds)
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
     * Pilot Light on while Android blocks Ovenlight's notifications: an Open settings row under
     * the header, ahead of Manage subscription, with the line that says so under it, and both go
     * as they come back on. Each app's menu switch reads off meanwhile (testAlertsFollowTheMenuAndAndroid).
     */
    @Test
    fun testBlockedNotificationsAreNamedWhilePilotLightIsOn() {
        var opened = 0
        val state = mutableStateOf(PilotLightScreenState(active = true, boughtHere = true, notificationsOff = true, computers = taken, openNotificationSettings = { opened++ }))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state.value, onBack = {}) } }
        inEveryLook { assertShows(PilotLightCopy.NOTIFICATIONS_OFF, "Open settings") }
        listOf(PilotLightCopy.ON, "Open settings", PilotLightCopy.NOTIFICATIONS_OFF, PilotLightCopy.MANAGE).zipWithNext { above, below ->
            assertTrue("$above above $below", top(above) < top(below))
        }
        reach("Open settings").performClick()
        assertEquals(1, opened)
        state.value = state.value.copy(notificationsOff = false)
        assertLacks(PilotLightCopy.NOTIFICATIONS_OFF, "Open settings")
        state.value = PilotLightScreenState(notificationsOff = true, plans = listOf(yearly, monthly))
        assertLacks(PilotLightCopy.NOTIFICATIONS_OFF, "Open settings")
    }

    /** The plans as Play gives them, Monthly first and so picked, each with its terms: Try it free buys the one picked. */
    @Test
    fun testWithoutPilotLightThePlansAreOffered() {
        val bought = mutableListOf<PilotLightPlan>()
        val before = java.time.ZonedDateTime.now()
        show(PilotLightScreenState(plans = listOf(monthly, yearly), buy = { plan, _ -> bought += plan }))
        val freeMonth = freeMonthLine(before)
        inEveryLook {
            assertShows("Yearly", PilotLightCopy.terms(yearly), "Monthly", PilotLightCopy.terms(monthly), PilotLightCopy.TRY_FREE, freeMonth, PilotLightCopy.RESTORE)
            assertLacks(PilotLightCopy.ON, PilotLightCopy.MANAGE, PilotLightCopy.MANAGED_ELSEWHERE)
        }
        assertTrue(top("Monthly") < top("Yearly"))
        composeRule.onNodeWithText("Monthly").assertIsSelected()
        reach(PilotLightCopy.TRY_FREE).performClick()
        reach("Yearly").performClick()
        reach(PilotLightCopy.TRY_FREE).performClick()
        assertEquals(listOf(monthly, yearly), bought)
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

    /**
     * On only while the relay is watching: the connector sends `checkedIn` only then, as `ovenlight status` reads it. A computer
     * the relay refused shows no row, since the relay won't watch it, and its line says why.
     */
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
        val refused = PilotLightStatus(refused = true, refusedFor = PilotLightStatus.RefusedFor.Closed, proof = "play:t", sleepAlert = SleepAlert(on = true), answered = java.time.Instant.EPOCH)
        state = state.copy(computers = mapOf(mac to PilotLightComputer.Status(refused)))
        assertShows("Pilot Light is off for your computer. ${PilotLightCopy.closed(many = false)}")
        assertLacks(PilotLightCopy.SLEEP_ALERT, PilotLightCopy.ALERT_NOT_WATCHED)
    }

    /**
     * An Offline Alert row is named whenever the owner has more than one computer, so a row under
     * another computer's line can't read as that computer's: with a refused computer, or one
     * without an alert, the one row there is named too. With one computer, it isn't.
     */
    @Test
    fun testTheAlertRowIsNamedWhenTheOwnerHasMoreThanOneComputer() {
        val pc = "sam-pc.tail1.ts.net"
        fun status(name: String, alert: Boolean = true, refused: Boolean = false) = PilotLightComputer.Status(PilotLightStatus(
            active = !refused, refused = refused, refusedFor = PilotLightStatus.RefusedFor.Closed.takeIf { refused }, proof = "play:t",
            sleepAlert = SleepAlert(on = true).takeIf { alert }, computer = name, checkedIn = java.time.Instant.EPOCH, answered = java.time.Instant.EPOCH,
        ))
        var state by mutableStateOf(PilotLightScreenState(active = true, computers = mapOf(mac to status("Riley’s MacBook"))))
        composeRule.setContent { PilotLightScreen(state, onBack = {}) }
        assertShows(PilotLightCopy.ALERT_ON)
        assertLacks("Riley’s MacBook")
        state = state.copy(computers = mapOf(mac to status("Riley’s MacBook", refused = true), pc to status("Sam’s PC")))
        assertShows("Sam’s PC", PilotLightCopy.ALERT_ON)
        assertLacks("Riley’s MacBook")
        state = state.copy(computers = mapOf(mac to status("Riley’s MacBook"), pc to status("Sam’s PC", alert = false)))
        assertShows("Riley’s MacBook", PilotLightCopy.ALERT_ON)
        assertLacks("Sam’s PC")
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
     * An owner whose computer reached the phone limit reads the line once: the small print's
     * phones sentence leaves while a computer's warning says it, keeping the one about computers,
     * and is back in every other state, the warnings ahead of it too. Only the plans page has the
     * small print.
     */
    @Test
    fun testTheLimitFootnoteHidesWhileTheLimitWarningShows() {
        val now = java.time.Instant.now()
        fun plansPage(json: String) = decoded(json).copy(active = false, plans = listOf(monthly, yearly))
        var state by mutableStateOf(plansPage("""{"active": true, "apps": [{"slug": "chores", "phoneLimit": 2}]}"""))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        inEveryLook { assertShows(fullLine, PilotLightCopy.FOOTNOTE, PilotLightCopy.COVERS) }
        assertLacks(PilotLightCopy.PHONES)
        state = plansPage("""{"active": true, "apps": [{"slug": "chores"}]}""")
        assertShows(PilotLightCopy.PHONES)
        // A pause or a refused purchase is the warning on screen instead.
        state = plansPage("""{"active": true, "mailboxHeldUntil": "${now.plus(java.time.Duration.ofHours(3))}", "mailboxHeldFor": "rate_limited", "apps": [{"slug": "chores", "phoneLimit": 2}]}""")
        assertLacks(fullLine)
        assertShows(PilotLightCopy.PHONES)
        state = plansPage("""{"active": false, "refused": true, "apps": [{"slug": "chores", "phoneLimit": 2}]}""")
        assertLacks(fullLine)
        assertShows(PilotLightCopy.PHONES)
        // A subscriber reads the warning in its computer's place, with no small print.
        state = plansPage("""{"active": true, "apps": [{"slug": "chores", "phoneLimit": 2}]}""").copy(active = true)
        assertShows(fullLine)
        assertLacks(PilotLightCopy.PHONES, PilotLightCopy.COVERS, PilotLightCopy.FOOTNOTE)
    }

    /** The relay's phone line held an app's notifications back: the computer's warning says why and how to make room, ahead of the sleep alert's. */
    @Test
    fun testAFullPhoneLineWarns() {
        show(decoded("""{"active": true, "alerts": true, "alertsDefault": false, "sleepPhoneLimit": 1, "apps": [{"slug": "chores", "phoneLimit": 2}, {"slug": "recipes"}]}"""))
        inEveryLook { assertShows(fullLine) }
        composeRule.onNodeWithText("The offline alert for", substring = true).assertDoesNotExist()
    }

    /** The relay holds the offline alert back from the owner's phones past its line, as `ovenlight status` says, naming the computer as the offline alert does. */
    @Test
    fun testASleepAlertPastItsLineWarns() {
        var state by mutableStateOf(decoded("""{"active": true, "alerts": true, "alertsDefault": false, "sleepPhoneLimit": 2, "apps": []}"""))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        val rest = " It reaches 20 phones at most, including any that got your apps’ notifications in the last 30 days. To make room, remove guests who no longer use your apps."
        inEveryLook { assertShows("The offline alert for the computer with Chores can’t reach 2 of your phones.$rest") }
        state = decoded("""{"active": true, "alerts": true, "alertsDefault": false, "sleepPhoneLimit": 1, "computer": "riley-mini", "apps": []}""")
        assertShows("The offline alert for riley-mini can’t reach 1 of your phones.$rest")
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

    /**
     * The lock takes the screen apart: each of its sheets open on the Settings sheet's place, the
     * offline alert, Missed this week and How it works, comes back open, and closes from there.
     */
    @Test
    fun testEachPilotLightSheetComesBackAfterTheLock() {
        val status = PilotLightStatus(active = true, sleepAlert = SleepAlert(on = true, utcOffset = 0), computer = "riley-mini", checkedIn = java.time.Instant.EPOCH, answered = java.time.Instant.EPOCH, apps = listOf(PilotLightStatus.AppCounts("recipes", missing = 1)))
        val state = PilotLightScreenState(active = true, computers = mapOf(mac to PilotLightComputer.Status(status)), appsOn = { listOf("Recipes") }, phoneOffset = 0)
        val place = RootSheet.Settings(SettingsPage.PilotLight)
        var locked by mutableStateOf(false)
        composeRule.setContent { Looked(look.value) { if (!locked) PilotLightScreen(state, onBack = {}, sheet = place.pilotLightSheet) } }
        for ((row, sheet, shows) in listOf(
            Triple(PilotLightCopy.SLEEP_ALERT, PilotLightSheet.Alert(mac), PilotLightCopy.alertSwitch("riley-mini")),
            Triple(PilotLightCopy.MISSED, PilotLightSheet.Missed, PilotLightCopy.MISSED_OPENING),
            Triple(PilotLightCopy.HOW_IT_WORKS, PilotLightSheet.HowItWorks, PilotLightCopy.AGENT_LINE),
        )) {
            reach(row).performClick()
            assertShows(shows)
            assertEquals(sheet, place.pilotLightSheet.value)
            composeRule.runOnIdle { locked = true }
            composeRule.runOnIdle { locked = false }
            assertShows(shows)
            closeSheet()
            assertLacks(shows)
            assertNull(place.pilotLightSheet.value)
        }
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

/** [text] as a person reads it, without the word joiners that keep an address on one line. */
private fun read(text: String) = text.replace("\u2060", "")

/** A node that shows [text] as a person reads it ([read]), the whole of it unless [substring]. */
private fun shows(text: String, substring: Boolean = false) = SemanticsMatcher("shows \"$text\"") { node ->
    node.config.getOrElseNullable(SemanticsProperties.Text) { null }.orEmpty().any { read(it.text).let { shown -> if (substring) text in shown else shown == text } }
}
