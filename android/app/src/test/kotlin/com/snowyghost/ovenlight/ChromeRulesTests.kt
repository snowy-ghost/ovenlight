package com.snowyghost.ovenlight

import android.view.MotionEvent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import java.net.URI
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the chrome follows the page (AppChrome.swift's WebViewObserver), and which header color an app remembers. */
class ChromeRulesTests {
    private val events = mutableListOf<String>()

    /** At 2 pixels a dp, with an 8 px touch slop. */
    private val gestures = ChromeGestures(density = 2f, touchSlop = 8f, onPull = { events += "pull" }, onScrollDown = { events += "down" }, onTap = { events += "tap" })

    private fun down(y: Float, x: Float = 200f, at: Long = 0) = gestures.touched(MotionEvent.ACTION_DOWN, x, y, at)
    private fun move(y: Float, x: Float = 200f, at: Long = 0) = gestures.touched(MotionEvent.ACTION_MOVE, x, y, at)
    private fun up(y: Float, x: Float = 200f, at: Long = 0) = gestures.touched(MotionEvent.ACTION_UP, x, y, at)

    /** A pull from the handle at 2 pixels a dp, with an 8 px touch slop, [y] further down each 16 ms, let go [heldFor] after its last move. */
    private fun pull(steps: Int, y: Float, follow: Boolean = true, heldFor: Long = 0): Pair<HandlePull, Boolean> {
        val pull = HandlePull(density = 2f, touchSlop = 8f, follow = follow)
        pull.down(0)
        for (step in 1..steps) pull.moved(0f, y, step * 16L)
        return pull to pull.lifted(steps * 16L + heldFor)
    }

    /** As the iPhone's PullsDown: home past 120 dp where the finger would come to rest, flicked or not. */
    @Test
    fun testAPullGoesHomePastItsThresholdOrFlicked() {
        // Slow and held still before letting go, so only the distance counts: 240 px is the line.
        assertTrue(pull(50, 5f, heldFor = 100).second)
        assertFalse(pull(46, 5f, heldFor = 100).second)
        // The same short pull, let go while moving, carries on past it: 1000 px a second for half a second.
        assertTrue(pull(15, 16f).second)
        assertFalse("held still, a flick flicks nothing", pull(15, 16f, heldFor = 100).second)
        // A short flick goes home, a slow short pull doesn't.
        assertTrue(pull(3, 20f).second)
        assertFalse(pull(10, 2f).second)
    }

    /** It starts past the touch slop going more down than sideways, and the app follows it then, and only then. */
    @Test
    fun testOnlyAPullDownTakesTheTouch() {
        val pull = HandlePull(density = 2f, touchSlop = 8f)
        pull.down(0)
        assertFalse("within the slop", pull.moved(0f, 6f, 16))
        assertEquals(0f, pull.offset)
        assertTrue(pull.moved(0f, 6f, 32))
        assertEquals(12f, pull.offset)
        assertTrue(pull.moved(0f, -20f, 48))
        assertEquals("never above where it started", 0f, pull.offset)
        // Sideways or up at the slop, the touch stays the view's, however it goes after.
        for ((x, y) in listOf(10f to 4f, 0f to -10f, 7f to -7f)) {
            val other = HandlePull(density = 2f, touchSlop = 8f)
            other.down(0)
            assertFalse(other.moved(x, y, 16))
            assertFalse(other.moved(0f, 400f, 32))
            assertEquals(0f, other.offset)
            assertFalse(other.lifted(48))
        }
        // Set off down, but more sideways than down where it lands, it goes nowhere.
        val aside = HandlePull(density = 2f, touchSlop = 8f)
        aside.down(0)
        assertTrue(aside.moved(0f, 10f, 16))
        assertTrue(aside.moved(400f, 300f, 32))
        assertFalse(aside.lifted(200))
    }

    /** With Remove animations on, the app doesn't follow, and the pull goes home all the same. */
    @Test
    fun testWithoutAnimationsThePullStillGoesHome() {
        val (gesture, home) = pull(50, 5f, follow = false, heldFor = 100)
        assertTrue(home)
        assertEquals(0f, gesture.offset)
    }

    /** Android only: the system takes a swipe that starts near the screen's top, so the band grows until the handle's middle is clear of it. */
    @Test
    fun testTheHandleSitsBelowTheSystemsSwipeFromTheTop() {
        fun mark(top: Float, statusBar: Float, cutout: Float, density: Float) = top + chromeBandHeight(top, statusBar, cutout, density) - 10 * density
        // Ovenlight_API36: a 142 px status bar around a camera cutout, which Android's swipe from
        // the top reaches 12 dp past, to 174 px. The handle's middle is 8 dp below it.
        assertEquals(79.25f, chromeBandHeight(142f, 142f, 142f, 2.625f), 0.01f)
        assertEquals(174f + 8 * 2.625f, mark(142f, 142f, 142f, 2.625f), 0.01f)
        // Ovenlight_API29: no cutout, and a 136 px status bar deeper than 24 dp, so the band is the handle's.
        assertEquals(55f, chromeBandHeight(136f, 136f, 0f, 2.75f), 0.01f)
        // A status bar already well below the cutout's reach changes nothing.
        assertEquals(20f, chromeBandHeight(60f, 60f, 30f, 1f), 0.01f)
        // A short status bar meets the 24 dp line.
        assertEquals(24f + 8 + 10 - 18, chromeBandHeight(18f, 18f, 0f, 1f), 0.01f)
        // In the lower half of split screen, with no status bar or cutout above, nothing reaches the band.
        assertEquals(40f, chromeBandHeight(0f, 0f, 0f, 2f), 0.01f)
        // A desktop window's caption bar, deeper than the line, leaves the band as it is.
        assertEquals(20f, chromeBandHeight(80f, 24f, 0f, 1f), 0.01f)
    }

    @Test
    fun testScrollingDownHidesItAndScrollingUpLeavesItBe() {
        down(800f)
        move(700f)
        // 12 dp is 24 px: 20 isn't enough, 30 is.
        gestures.scrolled(100, 120, 0)
        assertEquals(emptyList<String>(), events)
        gestures.scrolled(120, 130, 0)
        assertEquals(listOf("down"), events)
        // Any way up, short of the top, brings nothing back, and starts the count again.
        gestures.scrolled(130, 5, 0)
        gestures.scrolled(5, 25, 0)
        assertEquals(listOf("down"), events)
        up(900f)
        assertEquals("a drag is no tap", listOf("down"), events)
    }

    @Test
    fun testOnlyThePersonsOwnScrollingCounts() {
        // The page scrolling itself, with no finger down and no fling.
        gestures.scrolled(0, 400, 10_000)
        gestures.scrolled(400, 0, 10_000)
        assertEquals(emptyList<String>(), events)
        // A drag's fling carries on after the finger lifts, for a moment.
        down(800f, at = 0)
        move(780f, at = 10)
        up(760f, at = 20)
        gestures.scrolled(100, 130, 500)
        assertEquals(listOf("down"), events)
        gestures.scrolled(130, 160, 5_000)
        assertEquals("long after the fling", listOf("down"), events)
        // And a tap's doesn't: it never moved.
        events.clear()
        down(800f, at = 6_000)
        up(800f, at = 6_050)
        gestures.scrolled(160, 200, 6_100)
        assertEquals(listOf("tap"), events)
    }

    @Test
    fun testPullingPastTheTopBringsItBackOnce() {
        down(100f)
        move(110f)
        // WebView overscrolls the top: 40 dp, 80 px, from here.
        gestures.overscrolledTop()
        move(180f)
        assertEquals(emptyList<String>(), events)
        gestures.overscrolledTop()
        move(191f)
        move(400f)
        assertEquals(listOf("pull"), events)
        up(400f)
        assertEquals("a pull is no tap", listOf("pull"), events)
    }

    @Test
    fun testADragThePageKeepsIsNoPull() {
        // A map or an inner scroller takes the drag, so WebView never overscrolls.
        down(100f)
        move(400f)
        up(400f)
        assertEquals(emptyList<String>(), events)
        // And an overscroll with no finger down, or one the page scrolled away from, starts nothing.
        gestures.overscrolledTop()
        down(100f)
        move(110f)
        gestures.overscrolledTop()
        gestures.scrolled(0, 10, 0)
        move(400f)
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun testATapOnThePageHidesIt() {
        down(500f)
        move(505f, x = 205f)
        up(505f, x = 205f)
        assertEquals(listOf("tap"), events)
        // A sideways swipe, a carousel's, is no tap.
        down(500f)
        move(500f, x = 400f)
        up(500f, x = 400f)
        assertEquals(listOf("tap"), events)
        gestures.touched(MotionEvent.ACTION_DOWN, 200f, 500f, 0)
        gestures.touched(MotionEvent.ACTION_CANCEL, 200f, 500f, 0)
        assertEquals("a cancelled touch is no tap", listOf("tap"), events)
    }

    private val app = WebApp(name = "Recipes", startURL = URI("https://recipes.tail1.ts.net/"), themeColorHex = "#336699", id = UUID.fromString("0f0e0d0c-0b0a-0908-0706-050403020100"))

    @Test
    fun testBeforeAnyLoadTheManifestColorStandsInInLightModeOnly() {
        val tint = StatusBarTint(MemoryStore())
        assertEquals(themeColor("#336699"), tint.color(app, dark = false))
        assertNull(tint.color(app, dark = true))
        assertNull(tint.color(app.copy(themeColorHex = null), dark = false))
    }

    /**
     * Beside a remembered background, the band is the remembered header, or plain where the top
     * answered plain, never the manifest's theme color.
     */
    @Test
    fun testAPlainTopStartsPlainBesideAThemeColor() {
        val tint = StatusBarTint(MemoryStore())
        tint.rememberBackground("#ffffff", app, dark = false)
        assertNull("no header once a page has shown with no band of its own", tint.color(app, dark = false))
        // Apart from the remembered white, so neither stands in for the other.
        val plain = Color(0xfff2f2f2)
        assertEquals("the band starts plain", plain, coverBand(Cover.Placeholder, Color.White, tint.color(app, dark = false), plain))
    }

    @Test
    fun testRemembersEachAppearanceOnItsOwnWhenMostlyOpaque() {
        val store = MemoryStore()
        val tint = StatusBarTint(store)
        tint.remember("rgb(251, 244, 234)", app, dark = false)
        tint.remember("#1a1c1e", app, dark = true)
        assertEquals(themeColor("#fbf4ea"), tint.color(app, dark = false))
        assertEquals(themeColor("#1a1c1e"), tint.color(app, dark = true))
        assertEquals("under iOS's key", "#fbf4ea", store.getString("statusBarTint.0F0E0D0C-0B0A-0908-0706-050403020100.light"))
        // Half transparent or less, or not a color, leaves what was saved.
        tint.remember("rgba(0, 0, 0, 0.5)", app, dark = false)
        tint.remember("oklch(0.5 0.1 200)", app, dark = false)
        tint.remember(null, app, dark = false)
        assertEquals(themeColor("#fbf4ea"), tint.color(app, dark = false))
        tint.remember("rgba(10, 20, 30, 0.8)", app, dark = false)
        assertEquals(themeColor("#0a141e"), tint.color(app, dark = false))

        tint.forget(app)
        assertEquals("forgotten, the manifest's color again", themeColor("#336699"), tint.color(app, dark = false))
        assertNull(tint.color(app, dark = true))
    }

    @Test
    fun testReadsTheColorsChromiumWrites() {
        assertEquals("#fbf4ea", StatusBarTint.opaqueHex("rgb(251, 244, 234)"))
        assertEquals("#fbf4ea", StatusBarTint.opaqueHex("#FBF4EA"))
        assertEquals("#0a141e", StatusBarTint.opaqueHex("rgba(10, 20, 30, 0.51)"))
        assertNull(StatusBarTint.opaqueHex("rgba(0, 0, 0, 0)"))
        assertNull(StatusBarTint.opaqueHex("transparent"))
        assertNull(StatusBarTint.opaqueHex("#fff"))
    }

    @Test
    fun testReadsThePagesLook() {
        assertEquals(
            PageLook(cover = true, header = "#336699", background = "rgb(1, 2, 3)"),
            PageLook.decoded("""{"cover":true,"header":"#336699","background":"rgb(1, 2, 3)"}"""),
        )
        // A page that paints nothing has its canvas: dark under a dark color scheme, else the web view's white.
        assertEquals(PageLook(cover = false, header = "#ffffff", background = "#ffffff"), PageLook.decoded("""{"cover":false,"header":null,"background":null}"""))
        assertEquals(PageLook(cover = false, header = "#121212", background = "#121212"), PageLook.decoded("""{"cover":false,"header":null,"background":null,"darkCanvas":true}"""))
        assertEquals(PageLook(cover = false, header = "#121212", background = "rgb(1, 2, 3)"), PageLook.decoded("""{"cover":false,"background":"rgb(1, 2, 3)","darkCanvas":true}"""))
        // A web view painted in the app's remembered background has that canvas, unless the scheme is dark.
        assertEquals(PageLook(cover = false, header = "#1c1f26", background = "#1c1f26"), PageLook.decoded("""{"cover":false}""", lightCanvas = "#1c1f26"))
        assertEquals(PageLook(cover = false, header = "#121212", background = "#121212"), PageLook.decoded("""{"cover":false,"darkCanvas":true}""", lightCanvas = "#1c1f26"))
        // No answer, or not the script's, is a page that didn't ask to cover the screen.
        for (result in listOf("null", "42", "\"rgb(1, 2, 3)\"", null)) assertEquals(PageLook(cover = false), PageLook.decoded(result))
        // Android only: a plain-text 502 shown as the page is an app that isn't running.
        assertTrue(PageLook.appIsDown("""{"cover":false,"header":null,"background":null,"down":true}"""))
        for (result in listOf("""{"cover":false,"down":false}""", """{"cover":false}""", "null", null)) assertFalse(PageLook.appIsDown(result))
    }

    /** "Connecting…" reads on any color an app opens in, a mid-tone either side of the split between light and dark too. */
    /**
     * A claimed canvas is checked against the text on it, with the canvas the answer fills in: the
     * web view's, white or the remembered one, or Chromium's dark one. Text under a contrast of 3
     * with it makes the claim "not one color", and at the top plain unless a color scheme is
     * declared, when the band is the canvas. A color under half opaque says nothing.
     */
    @Test
    fun testACanvasClaimHoldsOnlyWhereItsTextReads() {
        val light = """{"cover":false,"canvasText":[["rgb(245, 245, 245)",2]]}"""
        assertEquals("light text on white", PageLook(cover = false, unknown = PageLook.Unknown(header = true, background = true)), PageLook.decoded(light))
        assertEquals("on the remembered dark canvas", PageLook(cover = false, header = "#1c1f26", background = "#1c1f26"), PageLook.decoded(light, lightCanvas = "#1c1f26"))
        assertEquals("on Chromium's dark canvas", PageLook(cover = false, header = "#121212", background = "#121212"), PageLook.decoded(light.replace("{", """{"darkCanvas":true,""")))
        assertEquals(
            "with a color scheme declared, the band is the canvas",
            PageLook(cover = false, header = "#ffffff", unknown = PageLook.Unknown(background = true)), PageLook.decoded(light.replace("{", """{"declared":true,""")),
        )
        assertEquals(
            "a painted middle stays painted",
            PageLook(cover = false, header = null, background = "rgb(1, 2, 3)", unknown = PageLook.Unknown(header = true)),
            PageLook.decoded(light.replace("{", """{"background":"rgb(1, 2, 3)",""")),
        )
        val white = PageLook(cover = false, header = "#ffffff", background = "#ffffff")
        fun canvasText(vararg colors: Pair<String, Int>) = PageLook.decoded("""{"cover":false,"canvasText":[${colors.joinToString(",") { (c, n) -> "[\"$c\",$n]" }}]}""")
        assertEquals("dark text on white", white, canvasText("rgb(0, 0, 0)" to 10, "#333333" to 5))
        assertEquals("pale captions among mostly dark text", white, canvasText("rgb(17, 24, 39)" to 54, "rgb(156, 163, 175)" to 16, "rgb(209, 213, 219)" to 1))
        assertEquals("less than half clashing", white, canvasText("rgb(0, 0, 0)" to 8, "rgb(255, 255, 255)" to 7))
        assertEquals("exactly half tips to not one color", PageLook(cover = false, unknown = PageLook.Unknown(header = true, background = true)), canvasText("rgb(0, 0, 0)" to 7, "rgb(255, 255, 255)" to 7))
        assertEquals("faint light text says nothing", white, canvasText("rgba(255, 255, 255, 0.4)" to 5))
        assertEquals(
            "nor does an entry that isn't a color and a length", white,
            PageLook.decoded("""{"cover":false,"canvasText":[["rgb(255, 255, 255)","7"],["rgb(255, 255, 255)"],"rgb(255, 255, 255)",["rgb(255, 255, 255)",0]]}"""),
        )
        assertEquals("a gray at 3 to 1 reads", true, readsOn("#949494", "#ffffff"))
        assertEquals("one just under doesn't", false, readsOn("#959595", "#ffffff"))
    }

    @Test
    fun testTheLaunchWordsReadOnAnyRememberedColor() {
        fun contrast(a: Color, b: Color) = (maxOf(a.luminance(), b.luminance()) + 0.05f) / (minOf(a.luminance(), b.luminance()) + 0.05f)
        for (level in 0..255) for (tint in listOf(Color(level, level, level), Color(level, 255 - level, level / 2))) {
            assertTrue("${primaryOn(tint)} on $tint: ${contrast(primaryOn(tint), tint)}", contrast(primaryOn(tint), tint) >= 4.5f)
        }
    }
}
