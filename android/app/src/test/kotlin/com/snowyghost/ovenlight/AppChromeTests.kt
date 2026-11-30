package com.snowyghost.ovenlight

import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import kotlin.math.pow
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.URI
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.robolectric.annotation.GraphicsMode

/** The open app's chrome in each state: tucked, shown, with its tip, and its menu for an owner's app and a shared one. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w412dp-h915dp")
// Real drawing, which the icons need.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppChromeTests {
    @get:Rule
    val composeRule = createComposeRule()

    private val recipes = WebApp(name = "Recipe Box", startURL = URI("https://recipe-box.tail1.ts.net/"), discovered = true)
    private val guide = WebApp(name = "House Guide", startURL = URI("https://house-guide.tail2.ts.net/"), membershipID = "m1", sharedBy = "Riley")

    private val look = mutableStateOf(Look.Light)
    private var loaded by mutableStateOf(false)
    private val done = mutableListOf<String>()

    private fun actions(feedback: Boolean = true, share: Boolean = false, leave: String? = null) = AppChromeActions(
        home = { done += "home" },
        reload = { done += "reload" },
        share = if (share) ({ done += "share" }) else null,
        sendFeedback = if (feedback) ({ done += "feedback" }) else null,
        reportProblem = { done += "report" },
        leave = leave?.let { AppChromeActions.Leave(it) { done += "leave" } },
        lock = { done += "lock" },
    )

    /** A store whose tip was closed already, unless [tip]. */
    private fun controller(tip: Boolean = false) = ChromeController(MemoryStore().apply { if (!tip) putBoolean(ChromeController.TIP_CLOSED_KEY, true) })

    private var tipWaits by mutableStateOf(false)

    /** The chrome's controller, which a test can swap for a fresh one after [show]. */
    private var shownController by mutableStateOf<ChromeController?>(null)

    /** [before]: composed in the same look ahead of the chrome. */
    private fun show(
        app: WebApp, controller: ChromeController, actions: AppChromeActions = actions(), touchExploration: Boolean = false,
        fontScale: Float = 1f, before: @Composable () -> Unit = {},
    ) {
        shownController = controller
        composeRule.setContent {
            Looked(look.value) {
                before()
                key(shownController) {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                        AppChrome(
                            app, icon = null, isLoaded = loaded, actions = actions, controller = shownController!!, header = MaterialTheme.colorScheme.background,
                            tipWaits = tipWaits, touchExploration = touchExploration,
                        )
                    }
                }
            }
        }
    }

    /** Runs [check] in each look, then the label checks on everything showing. */
    private fun inEveryLook(check: () -> Unit) = composeRule.inEveryLook(look) { check(); composeRule.checkAccessibility() }

    private fun node(description: String) = composeRule.onNodeWithContentDescription(description)

    private fun assertTucked() {
        node("Show app menu").assertIsDisplayed()
        node("All apps").assertDoesNotExist()
    }

    private fun assertShown(app: WebApp) {
        node("All apps").assertIsDisplayed()
        node("${app.name} options").assertIsDisplayed()
        node("Show app menu").assertDoesNotExist()
    }

    @Test
    fun testAppsOpenTuckedAwayAndTheHandleBringsThePillBack() {
        val controller = controller()
        show(recipes, controller)
        inEveryLook { assertTucked() }
        node("Show app menu").performClick()
        inEveryLook { assertShown(recipes) }
        node("All apps").performClick()
        assertEquals(listOf("home"), done)
    }

    /**
     * Android only: a tap just below the band counts as the handle's near its mark, where the split
     * screen divider's grip can cover the mark itself, and stays the page's off to the side.
     */
    @Test
    fun testATapJustBelowTheHandleBringsThePillBack() {
        show(recipes, controller())
        val below = with(composeRule.density) { ChromeHandleHeight.toPx() + 16.dp.toPx() }
        val aside = with(composeRule.density) { 100.dp.toPx() }
        composeRule.onRoot().performTouchInput { click(Offset(centerX - aside, below)) }
        assertTucked()
        composeRule.onRoot().performTouchInput { click(Offset(centerX, below)) }
        assertShown(recipes)
    }

    /**
     * A pull down on the handle or All apps goes home, slow or flicked, as on the iPhone (PullsDown),
     * and a short one does nothing. A tap on the handle still brings the pill back, and a pull that
     * starts in the page never goes home. Neither the tip nor a trial changes it, and going home
     * leaves the tip due.
     */
    @Test
    fun testAPullDownOnTheHandleOrAllAppsGoesHome() {
        val store = MemoryStore()
        val controller = ChromeController(store)
        loaded = true
        show(recipes, controller)
        composeRule.onNodeWithText("Your apps are up here").assertIsDisplayed()
        val dp = composeRule.density.density
        fun handle() = node("Show app menu")
        // Short and slow: 40 dp in a second.
        handle().performTouchInput { swipe(center, center + Offset(0f, 40 * dp), durationMillis = 1_000) }
        assertEquals(emptyList<String>(), done)
        assertTucked()
        // Long and slow, then a flick of 30 dp.
        handle().performTouchInput { swipe(center, center + Offset(0f, 200 * dp), durationMillis = 1_000) }
        assertEquals(listOf("home"), done)
        handle().performTouchInput { swipe(center, center + Offset(0f, 30 * dp), durationMillis = 50) }
        assertEquals(listOf("home", "home"), done)
        // The tip stays due, and still shows.
        assertTucked()
        assertTrue(controller.tipDue)
        assertFalse(store.getBoolean(ChromeController.TIP_CLOSED_KEY))
        composeRule.onNodeWithText("Your apps are up here").assertIsDisplayed()
        // A pull off to the side, in the page, is the page's.
        val aside = 100 * dp
        val below = (ChromeHandleHeight.value + 16) * dp
        composeRule.onRoot().performTouchInput { swipe(Offset(centerX - aside, below), Offset(centerX - aside, below + 200 * dp), durationMillis = 1_000) }
        assertEquals(listOf("home", "home"), done)
        // Sideways is no pull, and a tap is still a tap.
        handle().performTouchInput { swipe(center, center + Offset(150 * dp, 100 * dp), durationMillis = 1_000) }
        assertEquals(listOf("home", "home"), done)
        handle().performTouchInput { click() }
        assertShown(recipes)
        node("All apps").performTouchInput { swipe(center, center + Offset(0f, 200 * dp), durationMillis = 1_000) }
        assertEquals(listOf("home", "home", "home"), done)
        assertShown(recipes)
        // A trial's handle, with no tip to teach it, goes home all the same.
        shownController = ChromeController(MemoryStore(), teachesHandle = false)
        composeRule.waitForIdle()
        handle().performTouchInput { swipe(center, center + Offset(0f, 200 * dp), durationMillis = 1_000) }
        assertEquals(listOf("home", "home", "home", "home"), done)
    }

    /** Over a copy, the handle is its tag, and a pull on the tag goes home too. */
    @Test
    fun testAPullOnTheHandlesTagGoesHome() {
        composeRule.setContent {
            Looked(look.value) {
                AppChrome(
                    recipes, icon = null, isLoaded = true, actions = actions(), controller = controller(), header = MaterialTheme.colorScheme.background,
                    label = CopyLabel.liveAgain, touchExploration = false,
                )
            }
        }
        node("Live again. Show app menu").performTouchInput { swipe(center, center + Offset(0f, 200 * composeRule.density.density), durationMillis = 1_000) }
        assertEquals(listOf("home"), done)
    }

    /** A trial app shows no tip, even once its page has loaded. The tip stays due for the next app. */
    @Test
    fun testATrialAppShowsNoTipAndLeavesItDue() {
        val store = MemoryStore()
        val trial = ChromeController(store, teachesHandle = false)
        assertFalse(trial.tipDue)
        show(guide, trial)
        loaded = true
        composeRule.waitForIdle()
        assertTucked()
        composeRule.onNodeWithText("Your apps are up here").assertDoesNotExist()
        // Using the handle it would teach writes nothing either.
        node("Show app menu").performClick()
        composeRule.waitForIdle()
        assertShown(guide)
        assertFalse(store.getBoolean(ChromeController.TIP_CLOSED_KEY))
        assertTrue("the next app's tip is still due", ChromeController(store).tipDue)
    }

    /** The tip leaves the pill tucked and shows only once the page has loaded, pointing at the handle. */
    @Test
    fun testTheTipShowsOnlyOverATuckedHandleOnALoadedPage() {
        show(recipes, ChromeController(MemoryStore()))
        assertTucked()
        composeRule.onNodeWithText("Your apps are up here").assertDoesNotExist()
        loaded = true
        inEveryLook {
            assertTucked()
            composeRule.onNodeWithText("Your apps are up here").assertIsDisplayed()
            composeRule.onNodeWithText("Tap here to switch apps or open this app’s menu.").assertIsDisplayed()
        }
    }

    /**
     * The tip's caret points 4 dp under the handle's mark, and the handle, lying over the tip's top,
     * keeps its whole 48 dp target: a tap there on the tip brings the chrome out and closes the tip.
     */
    @Test
    fun testTheTipPointsRightUnderTheHandle() {
        var container = Color.Unspecified
        loaded = true
        val controller = ChromeController(MemoryStore())
        // Over a painted page, as an open app has, so only the tip is in the tip's color.
        show(recipes, controller) {
            container = cardColor
            androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
        }
        composeRule.onNodeWithText("Your apps are up here").assertIsDisplayed()
        val band = node("Show app menu").getUnclippedBoundsInRoot()
        val density = composeRule.density
        val mark = with(density) { (band.bottom - 8.dp).toPx() }
        val middle = with(density) { ((band.left + band.right) / 2).toPx() }
        // The first pixel down the handle's middle in the tip's color: the caret's point.
        val pixels = composeRule.onRoot().captureToImage().asAndroidBitmap()
        val want = container.toArgb()
        fun near(a: Int, b: Int) = (0..2).all { kotlin.math.abs((a shr (it * 8) and 0xFF) - (b shr (it * 8) and 0xFF)) <= 6 }
        val caret = (mark.toInt() until pixels.height).firstOrNull { near(pixels.getPixel(middle.toInt(), it), want) }
        val gap = caret?.let { with(density) { (it - mark).toDp() } }
        assertTrue("the caret's point $gap under the mark", gap != null && gap >= 3.dp && gap <= 6.dp)
        val onTipInReach = with(density) { (band.bottom + 24.dp).toPx() }
        composeRule.onRoot().performTouchInput { click(Offset(middle, onTipInReach)) }
        composeRule.waitForIdle()
        assertTrue("the handle took the tap", controller.isShown)
        assertFalse("the tip closed for good", controller.tipDue)
    }

    /**
     * An open app as AppHostView lays it out (no JVM harness runs AppHostView itself): the band in
     * the page's [header] and the page in white, under AppHostView's own cover layer, here Can't
     * Reach, and the chrome, whose mark and tip go by what is painted.
     */
    @Composable
    private fun OpenApp(covered: Boolean, header: Color, controller: ChromeController, seen: (CoverColors) -> Unit = {}) {
        val plain = LocalOvenColors.current.pageBackground
        val colors = coverColors(covered, header, Color.White, plain).also(seen)
        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().background(colors.background)) {
            androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth().background(colors.band).height(chromeBand))
            CoverLayer(if (covered) Cover.CantReach(ConnectionCopy.cantReachDetail(recipes)) else Cover.None, plain) { cover ->
                if (cover is Cover.CantReach) LoadErrorView(R.drawable.ic_computer, ConnectionCopy.cantReach(recipes.name), cover.detail, retry = {}, close = {})
            }
            AppChrome(recipes, icon = null, isLoaded = !covered, actions = actions(), controller = controller, header = colors.top, tipWaits = colors.cover > 0f, touchExploration = false)
        }
    }

    /**
     * Until the page shows, the cover covers the band too, and arrives over a shown page in one
     * frame. As it leaves in its one fade, the band beneath is already the page's header and holds
     * it on every frame, while what the status bar's icons and the handle sit on goes from the
     * cover's color to the band's. Between two shown pages the band fades from one header to the next.
     */
    @Test
    fun testTheCoverCoversTheBandAndLeavesInOneFade() {
        val plain = Color.Black
        val first = Color(0xFF1B3A2B)
        val page = Color(0xFFF2E6C8)
        var covered by mutableStateOf(true)
        var header by mutableStateOf(first)
        // Every frame's colors, with the header they were given.
        val frames = mutableListOf<Pair<Color, CoverColors>>()
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent { frames += header to coverColors(covered, header, Color.White, plain) }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(1f, frames.last().second.cover)
        assertEquals("under the cover", plain, frames.last().second.top)
        assertEquals(plain, frames.last().second.bottom)
        // The page shows: its look and the end of the cover come together.
        header = page
        covered = false
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeBy(COVER_FADE_MILLIS + 64L)
        val fade = frames.dropWhile { it.first != page }
        assertTrue("${fade.size} frames", fade.size * 16 >= COVER_FADE_MILLIS)
        var last = plain
        for ((index, frame) in fade.withIndex()) {
            val colors = frame.second
            assertEquals("frame $index: the band holds the page's header", page, colors.band)
            // What is painted only moves toward the page's colors, up from black to its light header.
            assertTrue("frame $index: ${colors.top} after $last", colors.top.luminance() >= last.luminance())
            last = colors.top
        }
        assertEquals(0f, fade.last().second.cover)
        assertEquals(page, fade.last().second.top)
        assertEquals("three-button navigation's on the page", Color.White, fade.last().second.bottom)
        // A cover over the shown page arrives at once, as its plain backing does, and the icons with it.
        covered = true
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("a cover arriving", 1f, frames.last().second.cover)
        assertEquals(plain, frames.last().second.top)
        assertEquals(plain, frames.last().second.bottom)
        covered = false
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeBy(COVER_FADE_MILLIS + 64L)
        // Another page, shown: the band fades to its header.
        header = first
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeBy(COVER_FADE_MILLIS / 2L)
        val band = frames.last().second.band
        assertTrue("mid-fade: $band", band != page && band != first)
        composeRule.mainClock.advanceTimeBy(COVER_FADE_MILLIS.toLong())
        assertEquals(first, frames.last().second.band)
        assertEquals(first, frames.last().second.top)
    }

    /**
     * The handle's mark, and the status bar's icons, which take what the mark sits on, contrast
     * with what is painted behind them: the cover's own color while a cover is up, the header's
     * once the page shows. A dark-header app in the light scheme shows the dark mark over the
     * cover and the light one over its page; a light-header app in the dark scheme, the reverse.
     */
    @Test
    fun testTheHandlesMarkContrastsWithACover() {
        var covered by mutableStateOf(true)
        var header by mutableStateOf(Color(0xFF1B3A2B))
        val controller = controller()
        var top = Color.Unspecified
        composeRule.setContent { Looked(look.value) { OpenApp(covered, header, controller) { top = it.top } } }
        fun luminance(argb: Int): Double {
            fun linear(c: Int) = (c / 255.0).let { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
            return 0.2126 * linear(argb shr 16 and 0xFF) + 0.7152 * linear(argb shr 8 and 0xFF) + 0.0722 * linear(argb and 0xFF)
        }
        // The mark's middle and the band beside it, as drawn.
        fun markAndBehind(): Pair<Double, Double> {
            composeRule.waitForIdle()
            val pixels = composeRule.onRoot().captureToImage().asAndroidBitmap()
            val (y, off) = with(composeRule.density) { (ChromeHandleHeight / 2).toPx().toInt() to 40.dp.toPx().toInt() }
            return luminance(pixels.getPixel(pixels.width / 2, y)) to luminance(pixels.getPixel(pixels.width / 2 + off, y))
        }
        fun contrast(a: Double, b: Double) = (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
        for ((scheme, color, lightMark) in listOf(Triple(Look.Light, Color(0xFF1B3A2B), true), Triple(Look.Dark, Color(0xFFF2E6C8), false))) {
            look.value = scheme
            header = color
            for (cover in listOf(true, false)) {
                covered = cover
                val (mark, behind) = markAndBehind()
                val where = "$scheme, ${if (cover) "over a cover" else "over the page"}"
                // The scheme's own over the cover, the header's over the page.
                val light = if (cover) scheme == Look.Dark else lightMark
                assertTrue("$where: the ${if (light) "light" else "dark"} mark", if (light) mark > behind else mark < behind)
                assertTrue("$where: ${contrast(mark, behind)}:1", contrast(mark, behind) >= 3.0)
                // SystemBarIcons: dark icons on a light top.
                assertEquals("$where: the status bar's icons", !light, top.isLight())
            }
        }
    }

    /**
     * Android only: a cover leaves the whole screen in one fade, so mid-fade the top left, in the
     * band, and the bottom right, on the page, are the same blend of the cover and a white page,
     * not one still under the cover and the other already the page's.
     */
    @Test
    fun testTheCoverFadesAsOneAcrossTheScreen() {
        var covered by mutableStateOf(true)
        val controller = controller()
        look.value = Look.Dark
        composeRule.setContent { Looked(look.value) { OpenApp(covered, Color.White, controller) } }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        covered = false
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeBy(COVER_FADE_MILLIS / 2L)
        val pixels = composeRule.onRoot().captureToImage().asAndroidBitmap()
        val corners = listOf(pixels.getPixel(2, 2), pixels.getPixel(pixels.width - 3, pixels.height - 3))
        fun hex(argb: Int) = "#%06x".format(argb and 0xFFFFFF)
        val red = corners.map { it shr 16 and 0xFF }
        assertTrue("mid-fade, neither the cover nor the page: ${corners.map(::hex)}", red.all { it in 16..239 })
        assertTrue("one fade: the top left ${hex(corners[0])}, the bottom right ${hex(corners[1])}", kotlin.math.abs(red[0] - red[1]) <= 4)
        composeRule.mainClock.autoAdvance = true
    }

    /**
     * A later open starts in the app's own colors: the background its page last showed is
     * remembered per appearance, under its own key beside the header's, and the launch
     * placeholder is painted in it across the whole screen from the first frame, with what the
     * bars' icons sit on and its words toned to read on it, and the page shows once it has painted
     * that background too. Here a white app on a dark phone. A first open, with nothing
     * remembered, starts on the plain background.
     */
    @Test
    fun testALaterOpenStartsInTheAppsOwnColors() {
        val store = MemoryStore()
        val tint = StatusBarTint(store)
        assertNull("before a first showing", tint.background(recipes, dark = true))
        tint.remember("#fdfdfd", recipes, dark = true)
        tint.rememberBackground("rgb(253, 253, 253)", recipes, dark = true)
        tint.rememberBackground("rgba(0, 0, 0, 0.3)", recipes, dark = true)
        assertEquals("a mostly clear color leaves what was saved", "#fdfdfd", tint.background(recipes, dark = true))
        assertNull("each appearance on its own", tint.background(recipes, dark = false))
        val id = recipes.id.toString().uppercase()
        assertEquals("under its own key", "#fdfdfd", store.getString("pageBackground.$id.dark"))
        assertEquals("the header's kept beside it", "#fdfdfd", store.getString("statusBarTint.$id.dark"))
        // It waits for the page to paint that background, so one dark by script shows already dark.
        val dark = "#111827"
        fun answer(painted: Boolean, background: String?) = """{"cover":false,"painted":$painted,"background":${background?.let { "\"$it\"" }}}"""
        assertFalse("a blank document", PageLook.readyToShow(answer(painted = false, background = null), dark))
        assertFalse("content, still white", PageLook.readyToShow(answer(painted = true, background = "rgb(255, 255, 255)"), dark))
        assertTrue("its own dark", PageLook.readyToShow(answer(painted = true, background = "rgb(20, 26, 42)"), dark))
        // Content with nothing painted behind it, as a page dark only by its script after load is:
        // the canvas shows, and it is the page's own. Where the scheme the page uses is light (none
        // declared, `light`, or `light dark` on a light phone) WebView draws the web view's white,
        // which Ovenlight never changes, so it waits for the script, up to the cap
        // (testALaterOpenOfAPageThatPaintsNothingYetWaitsForItsRememberedColor). Where it uses dark
        // (`dark`, or `light dark` on a dark phone) it draws its own #121212, which the script
        // reports as darkCanvas, and matches only a remembered #121212.
        assertFalse("content on the white canvas waits for the remembered dark", PageLook.readyToShow(answer(painted = true, background = null), dark))
        val lightDarkOnALightPhone = """{"cover":false,"painted":true,"background":null,"darkCanvas":false}"""
        assertFalse("a `light dark` page on a light phone, dark by script, waits for its script", PageLook.readyToShow(lightDarkOnALightPhone, dark))
        assertTrue("and shows at once where white is remembered", PageLook.readyToShow(lightDarkOnALightPhone, "#ffffff"))
        val onDarkScheme = """{"cover":false,"painted":true,"background":null,"darkCanvas":true}"""
        assertFalse("content on a dark color scheme's canvas", PageLook.readyToShow(onDarkScheme, dark))
        assertTrue("which is #121212", PageLook.readyToShow(onDarkScheme, PageLook.DARK_CANVAS))
        assertTrue("a first open waits for content alone", PageLook.readyToShow(answer(painted = true, background = "rgb(255, 255, 255)"), remembered = null))
        val waited = """{"cover":false,"painted":false,"background":"rgb(255, 255, 255)","waited":true}"""
        assertTrue("half a second past its load, by its own clock, as it is", PageLook.readyToShow(waited, dark))
        val white = themeColor(tint.background(recipes, dark = true))!!
        var opening by mutableStateOf<Color?>(white)
        var header by mutableStateOf(tint.color(recipes, dark = true))
        val seen = mutableListOf<Triple<CoverColors, Color, Color>>()
        look.value = Look.Dark
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            Looked(look.value) {
                val plain = LocalOvenColors.current.pageBackground
                val surface = coverSurface(Cover.Placeholder, opening, plain)
                seen += Triple(coverColors(true, null, null, plain, surface, coverBand(Cover.Placeholder, opening, header, plain)), plain, wordsOn(surface))
                CoverLayer(Cover.Placeholder, plain, opening, header) { LaunchPlaceholder(recipes, null, coverSurface(it, opening, plain)) }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        fun painted() = composeRule.onRoot().captureToImage().asAndroidBitmap().let { listOf(it.getPixel(2, 2), it.getPixel(it.width / 2, 2), it.getPixel(it.width - 3, it.height - 3)) }
        assertEquals("the whole screen in the app's white", List(3) { white.toArgb() }, painted())
        val (colors, plain, words) = seen.last()
        assertEquals("the status bar's icons sit on it", white, colors.top)
        assertEquals("three-button navigation's too", white, colors.bottom)
        assertTrue("a dark phone", plain.luminance() < 0.2f)
        assertTrue("words $words dark enough to read on white", words.luminance() < 0.2f)
        // Its band not remembered, as over a top that isn't one color: the band is plain.
        header = null
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("the band plain, the rest in the app's white", listOf(plain.toArgb(), plain.toArgb(), white.toArgb()), painted())
        assertEquals("the status bar's icons sit on the band", plain, seen.last().first.top)
        assertEquals("three-button navigation's on the white", white, seen.last().first.bottom)
        // Nothing remembered: a first open.
        opening = null
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(List(3) { plain.toArgb() }, painted())
        assertEquals(plain, seen.last().first.top)
        composeRule.mainClock.autoAdvance = true
    }

    /**
     * A page that goes back under its cover, as it crosses to its copy or its renderer ends,
     * comes back in what it showed in and remembered meanwhile, and a cover leaving keeps its
     * color though that is remembered as it leaves.
     */
    @Test
    fun testACoverComingBackIsInWhatIsRememberedNow() {
        val tint = StatusBarTint(PreferencesStore(ApplicationProvider.getApplicationContext()))
        var covered by mutableStateOf(true)
        val seen = mutableListOf<String?>()
        composeRule.setContent { seen += rememberPageBackground(recipes, covered) }
        composeRule.waitForIdle()
        assertNull("a first open", seen.last())
        // The page shows, and what it shows in is remembered as it does.
        for (dark in listOf(false, true)) tint.rememberBackground("#111827", recipes, dark)
        covered = false
        composeRule.waitForIdle()
        assertNull("kept as the cover leaves", seen.last())
        covered = true
        composeRule.waitForIdle()
        assertEquals("back under the cover", "#111827", seen.last())
        tint.forget(recipes)
    }

    /**
     * Ovenlight's own screens, the node's card and every error, stay on the plain background even
     * for an app whose own is remembered: they are Ovenlight speaking, not the app opening.
     */
    @Test
    fun testTheNodesCardAndErrorsStayOnTheSystemBackground() {
        val opening = Color(0xFFF2E6C8)
        val plain = Color.Black
        val own = listOf(
            Cover.Node(NodeActionOverlay.Action.SignIn), Cover.Node(NodeActionOverlay.Action.OwnerApproval), Cover.Node(NodeActionOverlay.Action.Failed("x")),
            Cover.CantReach("x"), Cover.CouldNotConnect, Cover.Offline, Cover.Error("x"),
        )
        for (cover in own) assertEquals("$cover", plain, coverSurface(cover, opening, plain))
        assertEquals(opening, coverSurface(Cover.Placeholder, opening, plain))
        // As painted: Can't Reach, for an app that opened in its own color.
        look.value = Look.Dark
        val detail = ConnectionCopy.cantReachDetail(recipes)
        var system = Color.Unspecified
        composeRule.setContent {
            Looked(look.value) {
                system = LocalOvenColors.current.pageBackground
                CoverLayer(Cover.CantReach(detail), system, opening) { cover ->
                    if (cover is Cover.CantReach) LoadErrorView(R.drawable.ic_computer, ConnectionCopy.cantReach(recipes.name), cover.detail, retry = {}, close = {})
                }
            }
        }
        composeRule.waitForIdle()
        val pixels = composeRule.onRoot().captureToImage().asAndroidBitmap()
        for ((x, y) in listOf(2 to 2, pixels.width / 2 to 2, pixels.width - 3 to pixels.height - 3)) {
            assertEquals("at $x, $y", system.toArgb(), pixels.getPixel(x, y))
        }
    }

    /** At the largest font size in a short window on its side, the tip scrolls to its last line and Got it. */
    @Test
    @Config(qualifiers = "w700dp-h240dp-land")
    fun testTheHandleTipFitsTheLargestTextOnItsSide() {
        loaded = true
        show(recipes, ChromeController(MemoryStore()), fontScale = 2f)
        composeRule.onNodeWithText("Your apps are up here").assertIsDisplayed()
        composeRule.onNodeWithText("Tap here to switch apps or open this app’s menu.").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Got it").performScrollTo().assertIsDisplayed()
    }

    /** Got it closes the tip for good and leaves the pill tucked; a tap on the handle it points at closes it for good too, bringing the pill back. */
    @Test
    fun testTheHandlesTapOrItsCloseButtonClosesTheTipForGood() {
        val closed = MemoryStore()
        loaded = true
        show(recipes, ChromeController(closed))
        composeRule.onNodeWithText("Got it").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Your apps are up here").assertDoesNotExist()
        assertTrue("closed for good", closed.getBoolean(ChromeController.TIP_CLOSED_KEY))
        assertFalse(ChromeController(closed).tipDue)
        assertTucked()

        val tapped = MemoryStore()
        shownController = ChromeController(tapped)
        composeRule.onNodeWithText("Your apps are up here").assertIsDisplayed()
        node("Show app menu").performClick()
        composeRule.waitForIdle()
        assertShown(recipes)
        composeRule.onNodeWithText("Your apps are up here").assertDoesNotExist()
        assertTrue("closed for good", tapped.getBoolean(ChromeController.TIP_CLOSED_KEY))
    }

    @Test
    fun testTheTipSaysWhatTheHandleDoes() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("Your apps are up here", context.getString(R.string.chrome_tip_title))
        assertEquals("Tap here to switch apps or open this app’s menu.", context.getString(R.string.chrome_tip_body))
    }

    /**
     * The pill pulled back while the tip shows takes the tip away and leaves it due. This drives
     * the controller's pull alone, which takes nothing more: tucked again, it's back. On a phone a
     * pull starts with a page touch, which also puts the tip away for this open (as Back does,
     * testBackPutsTheTipAwayForThisOpen), so it waits for the next open.
     */
    @Test
    fun testAPullTakesTheTipAwayAndLeavesItDue() {
        val store = MemoryStore()
        val controller = ChromeController(store)
        loaded = true
        show(recipes, controller)
        composeRule.onNodeWithText("Your apps are up here").assertIsDisplayed()
        controller.reveal(fromHandle = false)
        composeRule.waitForIdle()
        assertShown(recipes)
        composeRule.onNodeWithText("Your apps are up here").assertDoesNotExist()
        assertFalse(store.getBoolean(ChromeController.TIP_CLOSED_KEY))
        assertTrue(controller.tipDue)
        controller.hide()
        composeRule.waitForIdle()
        assertTucked()
        composeRule.onNodeWithText("Your apps are up here").assertIsDisplayed()
    }

    /** The tip's type takes Material's rich tooltip roles: the title leads, on the stronger color. */
    @Test
    fun testTheTipsTitleLeadsItsText() {
        lateinit var colors: ColorScheme
        lateinit var type: Typography
        loaded = true
        show(recipes, ChromeController(MemoryStore())) {
            colors = MaterialTheme.colorScheme
            type = MaterialTheme.typography
        }
        fun style(text: String): TextStyle {
            val results = mutableListOf<TextLayoutResult>()
            composeRule.onNodeWithText(text).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
            return results.single().layoutInput.style
        }
        val title = style("Your apps are up here")
        val body = style("Tap here to switch apps or open this app’s menu.")
        assertEquals(type.titleSmall.fontSize, title.fontSize)
        assertEquals(type.titleSmall.fontWeight, title.fontWeight)
        assertEquals(colors.onSurface, title.color)
        assertEquals(type.bodyMedium.fontSize, body.fontSize)
        assertEquals(colors.onSurfaceVariant, body.color)
    }

    /** A keyboard reaches Got it after the handle, and the tip takes no focus as it appears. */
    @Test
    fun testAKeyboardReachesGotIt() {
        val store = MemoryStore()
        lateinit var modes: InputModeManager
        loaded = true
        show(recipes, ChromeController(store)) { modes = LocalInputModeManager.current }
        composeRule.onNodeWithText("Your apps are up here").assertIsDisplayed()
        composeRule.onNode(isFocused()).assertDoesNotExist()
        // As a keyboard leaves it: in touch mode Compose offers no focus.
        composeRule.runOnIdle { modes.requestInputMode(InputMode.Keyboard) }
        composeRule.onNodeWithText("Got it").assertIsNotFocused()
        node("Show app menu").performSemanticsAction(SemanticsActions.RequestFocus)
        node("Show app menu").assertIsFocused()
        composeRule.onRoot().performKeyInput { pressKey(Key.Tab) }
        composeRule.onNodeWithText("Got it").assertIsFocused()
        composeRule.onRoot().performKeyInput { pressKey(Key.Enter) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Your apps are up here").assertDoesNotExist()
        assertTrue("closed for good", store.getBoolean(ChromeController.TIP_CLOSED_KEY))
    }

    /** Back puts the tip away for this open before Back does anything else; it stays due. */
    @Test
    fun testBackPutsTheTipAwayForThisOpen() {
        val store = MemoryStore()
        val controller = ChromeController(store)
        lateinit var back: OnBackPressedDispatcher
        var appBack = 0
        loaded = true
        show(recipes, controller) {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            BackHandler { appBack++ }
        }
        composeRule.onNodeWithText("Your apps are up here").assertIsDisplayed()
        composeRule.runOnIdle { back.onBackPressed() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Your apps are up here").assertDoesNotExist()
        assertEquals("the app's own Back waits", 0, appBack)
        assertTrue(controller.tipDue)
        assertFalse(store.getBoolean(ChromeController.TIP_CLOSED_KEY))
        // Away for this open: the bar coming and going doesn't bring it back.
        controller.reveal(fromHandle = false)
        controller.hide()
        composeRule.waitForIdle()
        assertTucked()
        composeRule.onNodeWithText("Your apps are up here").assertDoesNotExist()
        composeRule.runOnIdle { back.onBackPressed() }
        assertEquals(1, appBack)
    }

    @Test
    fun testItTucksAwayOnScrollAndComesBackOnAPull() {
        val controller = controller()
        show(recipes, controller)
        controller.reveal(fromHandle = false)
        composeRule.waitForIdle()
        assertShown(recipes)
        controller.hide()
        composeRule.waitForIdle()
        assertTucked()
        controller.reveal(fromHandle = false)
        composeRule.waitForIdle()
        assertShown(recipes)
        // Once revealed, the person has it: a load doesn't hide it on its own.
        loaded = true
        composeRule.mainClock.advanceTimeBy(5_000)
        composeRule.waitForIdle()
        assertShown(recipes)
    }

    @Test
    fun testTalkBackKeepsItShown() {
        val controller = controller()
        show(recipes, controller, touchExploration = true)
        inEveryLook { assertShown(recipes) }
        controller.hide()
        composeRule.waitForIdle()
        assertShown(recipes)
    }

    /** Android only: the tip is one of Ovenlight's own surfaces over the page, so while it shows the page raises nothing (OvenlightCovers). */
    @Test
    fun testTheTipCoversThePageWhileItShows() {
        val controller = ChromeController(MemoryStore())
        loaded = true
        show(recipes, controller)
        composeRule.onNodeWithText("Your apps are up here").assertIsDisplayed()
        assertTrue(OvenlightCovers.up)

        composeRule.onNodeWithText("Got it").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Your apps are up here").assertDoesNotExist()
        assertFalse(OvenlightCovers.up)
    }

    /** The tip teaches the handle, which TalkBack never shows: it waits until TalkBack is off. */
    @Test
    fun testTalkBackGetsNoTip() {
        val controller = ChromeController(MemoryStore())
        loaded = true
        show(recipes, controller, touchExploration = true)
        inEveryLook { assertShown(recipes) }
        composeRule.onNodeWithText("Your apps are up here").assertDoesNotExist()
        assertTrue("still due once TalkBack is off", controller.tipDue)
    }

    /**
     * The tip comes in once the cover's fade has ended, never over the cover as it fades, and
     * fades in itself. A fade the page went back under ends nothing: the tip waits out the next.
     */
    @Test
    fun testTheTipComesInAfterThePagesFade() {
        var covered by mutableStateOf(true)
        val tip = "Your apps are up here"
        val controller = ChromeController(MemoryStore())
        composeRule.setContent { Looked(look.value) { OpenApp(covered, Color(0xFF1B3A2B), controller) } }
        composeRule.onNodeWithText(tip).assertDoesNotExist()
        composeRule.mainClock.autoAdvance = false
        covered = false
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeBy(COVER_FADE_MILLIS / 2L)
        covered = true
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText(tip).assertDoesNotExist()
        covered = false
        Snapshot.sendApplyNotifications()
        val shown = composeRule.mainClock.currentTime
        while (composeRule.onAllNodesWithText(tip).fetchSemanticsNodes().isEmpty()) {
            composeRule.mainClock.advanceTimeByFrame()
            assertTrue("no tip after ${composeRule.mainClock.currentTime - shown} ms", composeRule.mainClock.currentTime - shown < 1_000)
        }
        val after = composeRule.mainClock.currentTime - shown
        // The fade starts on the frame after the page shows, and the tip on the frame after it ends.
        assertTrue("the tip came in $after ms after the page showed", after >= COVER_FADE_MILLIS && after <= COVER_FADE_MILLIS + 64)
        composeRule.mainClock.autoAdvance = true
        composeRule.onNodeWithText(tip).assertIsDisplayed()
    }

    /** Android only: over a cover, the tip waits, and shows once that's gone. */
    @Test
    fun testTheTipWaitsOverACover() {
        val controller = ChromeController(MemoryStore())
        tipWaits = true
        loaded = true
        show(recipes, controller)
        assertTucked()
        composeRule.onNodeWithText("Your apps are up here").assertDoesNotExist()
        tipWaits = false
        composeRule.onNodeWithText("Your apps are up here").assertIsDisplayed()
    }

    @Test
    fun testTheSnapshotFrameShowsNoChrome() {
        val controller = controller()
        controller.reveal()
        show(recipes, controller)
        assertShown(recipes)
        // On the very next frame, with no time for an exit animation, it's gone.
        composeRule.mainClock.autoAdvance = false
        controller.hiddenForSnapshot = true
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        node("All apps").assertDoesNotExist()
        node("Show app menu").assertDoesNotExist()
        controller.hiddenForSnapshot = false
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        assertShown(recipes)
        composeRule.mainClock.autoAdvance = true
    }

    /** A page that comes back live while Ovenlight's lock is up says nothing: TalkBack would read an app the lock hides. */
    @Test
    fun testLiveAgainSaysNothingWhileTheLockIsUp() {
        val announcer = CopyAnnouncer()
        val backLive = MutableStateFlow(0)
        val locked = MutableStateFlow(true)
        composeRule.setContent { LaunchedEffect(Unit) { announcer.sayLiveAgain(backLive, locked, "Recipe Box") } }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        backLive.value = 1
        repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
        assertEquals("", announcer.text)
        locked.value = false
        backLive.value = 2
        repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
        assertEquals("Recipe Box is live again", announcer.text)
        composeRule.mainClock.autoAdvance = true
    }

    /** The offer to go live is said each time it starts to show, once however long it stays, and not while the lock is up. */
    @Test
    fun testAndroidOnlyCanGoLiveIsSaidOnceEachTimeItShows() {
        val announcer = CopyAnnouncer()
        val offers = MutableStateFlow(false)
        val locked = MutableStateFlow(false)
        composeRule.setContent { LaunchedEffect(Unit) { announcer.sayCanGoLive(offers, locked, "Recipe Box") } }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        offers.value = true
        repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
        assertEquals(ConnectionCopy.canGoLiveSaid("Recipe Box"), announcer.text)
        composeRule.mainClock.advanceTimeBy(6_000)
        assertEquals("said once", "", announcer.text)
        offers.value = false
        repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
        locked.value = true
        offers.value = true
        repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
        assertEquals("not under the lock", "", announcer.text)
        offers.value = false
        repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
        locked.value = false
        offers.value = true
        repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
        assertEquals("said again as it shows again", ConnectionCopy.canGoLiveSaid("Recipe Box"), announcer.text)
        composeRule.mainClock.autoAdvance = true
    }

    /** A page back live shows Live again for 3 seconds, where the label was ([CopyLabel.shown]). */
    @Test
    fun testLiveAgainShowsForThreeSeconds() {
        val backLive = MutableStateFlow(0)
        var shown = false
        composeRule.setContent { shown = liveAgainShown(backLive) }
        composeRule.waitForIdle()
        assertFalse("not for the page's first value", shown)
        composeRule.mainClock.autoAdvance = false
        backLive.value = 1
        repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
        assertTrue(shown)
        composeRule.mainClock.advanceTimeBy(3_100)
        assertFalse(shown)
        composeRule.mainClock.autoAdvance = true
    }

    private fun openMenu(app: WebApp) {
        node("${app.name} options").performClick()
        composeRule.waitForIdle()
    }

    private fun assertMenu(vararg items: String) {
        for (item in items) composeRule.onNodeWithText(item).assertIsDisplayed()
    }

    private fun assertNotInMenu(vararg items: String) {
        for (item in items) composeRule.onNodeWithText(item).assertDoesNotExist()
    }

    @Test
    fun testTheOwnersMenu() {
        val controller = controller()
        controller.reveal()
        show(recipes, controller, actions(share = true))
        inEveryLook {
            openMenu(recipes)
            assertMenu("Reload", "Share", "Send feedback", "Report a problem", "Lock Ovenlight")
            // The pill's own button goes to all apps.
            assertNotInMenu("Leave Riley’s apps", "All apps")
            composeRule.onNodeWithText("Reload").performClick()
            composeRule.waitForIdle()
        }
        assertEquals(listOf("reload", "reload", "reload"), done)
        done.clear()
        for (item in listOf("Share", "Send feedback", "Report a problem", "Lock Ovenlight")) {
            openMenu(recipes)
            composeRule.onNodeWithText(item).performClick()
            composeRule.waitForIdle()
        }
        assertEquals(listOf("share", "feedback", "report", "lock"), done)
    }

    @Test
    fun testAnOwnersAppBeforeItLoadsOrWithoutSharingOffersLess() {
        val controller = controller()
        controller.reveal()
        show(recipes, controller, actions(feedback = false))
        openMenu(recipes)
        assertMenu("Reload", "Report a problem", "Lock Ovenlight")
        assertNotInMenu("Share", "Send feedback")
        composeRule.checkAccessibility()
    }

    @Test
    fun testASharedAppsMenu() {
        val controller = controller()
        controller.reveal()
        show(guide, controller, actions(leave = "Riley"))
        inEveryLook {
            openMenu(guide)
            assertMenu("Reload", "Send feedback to Riley", "Report a problem", "Leave Riley’s apps", "Lock Ovenlight")
            assertNotInMenu("Share", "Send feedback")
            composeRule.onNodeWithText("Leave Riley’s apps").performClick()
            composeRule.waitForIdle()
        }
        assertEquals(listOf("leave", "leave", "leave"), done)
    }

    /**
     * The Notifications item is a switch to TalkBack that reads whether the app's notifications
     * show each time the menu opens: off while Android blocks them, whatever the switch last set.
     */
    @Test
    fun testTheNotificationsSwitchReadsItsStateAtEachOpening() {
        var shown = true
        val set = mutableListOf<Boolean>()
        val controller = controller()
        controller.reveal()
        show(recipes, controller, actions().copy(notifications = AppChromeActions.Notifications({ shown }) { set += it }))
        val item = hasText("Notifications") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        openMenu(recipes)
        composeRule.onNode(item).assertIsOn().performClick()
        composeRule.waitForIdle()
        // Android's settings turned them off meanwhile.
        shown = false
        openMenu(recipes)
        composeRule.onNode(item).assertIsOff().performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(false, true), set)
    }

    /** The handle's tag keeps to the band the handle has, at any font size. */
    @Test
    fun testTheTagKeepsToTheHandlesStrip() {
        val tags = listOf("Saved 12:59 PM", "Saved Sep 30", ConnectionCopy.lookingTag, ConnectionCopy.notSavedTag, ConnectionCopy.cantReachTag, ConnectionCopy.goLive)
        val cantReach = CopyLabel.cantReach("Riley", looking = false)
        assertEquals(ConnectionCopy.cantReachTag, cantReach.tag)
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                Column {
                    tags.forEach {
                        val icon = when (it) {
                            cantReach.tag -> cantReach.icon
                            ConnectionCopy.goLive -> CopyLabel.goLiveIcon
                            else -> CopyLabel.copyIcon
                        }
                        CopyTag(it, Modifier.testTag(it), icon = icon)
                    }
                }
            }
        }
        for (tag in tags) {
            val bounds = composeRule.onNodeWithTag(tag).getUnclippedBoundsInRoot()
            assertTrue(tag, bounds.width <= 120.dp)
            assertTrue(tag, bounds.height <= ChromeHandleHeight)
        }
    }

    /**
     * Spelled out, the widest copy labels, from yesterday at a two-digit hour on the 12-hour
     * clock and from a date that shows its year, fit the handle whole on a 360 dp phone at the
     * default text size.
     */
    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun testACopysLabelSpelledOutFitsASmallPhone() {
        val zone = ZoneId.systemDefault()
        val now = LocalDate.now().atTime(9, 0).atZone(zone).toInstant()
        val yesterday = LocalDate.now().minusDays(1).atTime(22, 47).atZone(zone).toInstant()
        val lastYear = LocalDate.now().minusDays(400).withDayOfMonth(28).atTime(22, 47).atZone(zone).toInstant()
        var label by mutableStateOf(CopyLabel.of(yesterday, owner = null, looking = false, notSaved = false, now = now, hours24 = false, spelledOut = true))
        composeRule.setContent {
            Looked(look.value) {
                AppChrome(
                    recipes, icon = null, isLoaded = true, actions = actions(), controller = controller(), header = MaterialTheme.colorScheme.background,
                    label = label, touchExploration = false,
                )
            }
        }
        for (made in listOf(yesterday, lastYear)) {
            label = CopyLabel.of(made, owner = null, looking = false, notSaved = false, now = now, hours24 = false, spelledOut = true)
            composeRule.waitForIdle()
            node("${label.text}. Show app menu").assertIsDisplayed()
            val text = composeRule.onNodeWithText(label.text, useUnmergedTree = true).getUnclippedBoundsInRoot()
            val width = text.right - text.left
            // Clipped, the text would take every point it was given and end at the screen's edge.
            assertTrue("${label.text}: ${width.value} dp wide, ends at ${text.right.value} dp", text.right < 360.dp - 16.dp)
        }
    }

    /** Beside a label the pill shows the app's icon alone, and the label in full where it fits, else as its tag. */
    @Test
    fun testBesideALabelThePillShowsTheIconAloneAndTheLabelInFullOrAsItsTag() {
        var label by mutableStateOf<CopyLabel?>(null)
        composeRule.setContent {
            Looked(look.value) {
                AppChrome(
                    recipes, icon = null, isLoaded = true, actions = actions(), controller = controller(), header = MaterialTheme.colorScheme.background,
                    label = label, touchExploration = true,
                )
            }
        }
        fun placed(tag: String) = composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().any { it.layoutInfo.isPlaced }
        assertTrue("the name shows without a label", node("Recipe Box options").getUnclippedBoundsInRoot().width > 120.dp)
        label = CopyLabel("Saved 9 AM", "9 AM")
        composeRule.waitForIdle()
        assertTrue("the icon and chevron alone", node("Recipe Box options").getUnclippedBoundsInRoot().width < 120.dp)
        assertTrue(placed(LABEL_FULL))
        assertFalse(placed(LABEL_TAG))
        val long = CopyLabel("Saved copy from yesterday, 9:47 PM, while Riley’s computer was asleep", "Saved Nov 20")
        label = long
        composeRule.waitForIdle()
        assertTrue(placed(LABEL_TAG))
        assertFalse(placed(LABEL_FULL))
        node(long.text).assertIsDisplayed()
        // An app whose name leaves the offer no room says Go live, and its button the offer in full.
        val planner = "The Whole Family’s Weekly Recipe Planner"
        label = CopyLabel.of(Instant.now(), null, looking = false, notSaved = false, hours24 = false, goLive = planner)
        composeRule.waitForIdle()
        assertTrue(placed(LABEL_TAG))
        assertFalse(placed(LABEL_FULL))
        node(ConnectionCopy.canGoLive(planner)).assertIsDisplayed()
        composeRule.checkAccessibility()
    }

    /** Back live from its copy, the handle's tag says so, and the pill's label offers nothing to tap. */
    @Test
    fun testComingBackLiveShowsLiveAgainInTheTag() {
        var touch by mutableStateOf(false)
        composeRule.setContent {
            Looked(look.value) {
                AppChrome(
                    recipes, icon = null, isLoaded = true, actions = actions(), controller = controller(), header = MaterialTheme.colorScheme.background,
                    label = CopyLabel.liveAgain, touchExploration = touch,
                )
            }
        }
        node("Live again. Show app menu").assertIsDisplayed()
        touch = true
        composeRule.waitForIdle()
        node("Live again").assertIsDisplayed().assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
        composeRule.checkAccessibility()
    }

    /** The copy's dialog and Can't reach's: Try again is their confirming button, on the end side, and OK dismisses. */
    @Test
    fun testTheCopysDialogConfirmsWithTryAgain() {
        composeRule.setContent { Looked(look.value) { TryAgainDialog("Title", "Detail", tryAgain = { done += "try again" }, close = { done += "close" }) } }
        val tryAgain = composeRule.onNodeWithText("Try again").getUnclippedBoundsInRoot()
        val ok = composeRule.onNodeWithText("OK").getUnclippedBoundsInRoot()
        assertTrue("Try again sits after OK", tryAgain.left > ok.left)
        composeRule.onNodeWithText("Try again").performClick()
        assertEquals(listOf("try again"), done)
        composeRule.onNodeWithText("OK").performClick()
        assertEquals(listOf("try again", "close"), done)
    }

    /** Nothing a guest sees in the chrome or Send feedback names the network. */
    @Test
    fun testGuestsSeeNoNetworkName() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val labels = R.string::class.java.fields.filter { it.name.startsWith("chrome_") || it.name.startsWith("feedback_") }
        assertTrue(labels.size > 15)
        for (field in labels) CopyRules.assertNeutral(context.getString(field.getInt(null), "Riley", "House Guide"))
    }
}
