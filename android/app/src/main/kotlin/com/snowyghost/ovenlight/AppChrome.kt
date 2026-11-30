package com.snowyghost.ovenlight

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityManager
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.captionBarIgnoringVisibility
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.paddingFromBaseline
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.graphics.createBitmap
import androidx.core.view.drawToBitmap
import java.net.URI
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** What the chrome can do for the open app. Null leaves an item out of the menu. */
data class AppChromeActions(
    val home: () -> Unit = {},
    val reload: () -> Unit = {},
    /** The owner's own shareable apps only: invite someone to this app. */
    val share: (() -> Unit)? = null,
    /** Apps served by an Ovenlight connector, once loaded: a note and a screenshot to whoever runs it. */
    val sendFeedback: (() -> Unit)? = null,
    /** Over a copy, Send feedback shows turned off, with when it comes back: the computer would take the note. */
    val sendFeedbackUnavailable: String? = null,
    /** Every app: an email to the team behind Ovenlight. */
    val reportProblem: () -> Unit = {},
    /** Apps someone shared: leave all of that person's apps. */
    val leave: Leave? = null,
    val lock: () -> Unit = {},
    /** While the chrome has a label (a copy, or calls that can't reach the computer): what it means, and Try again. */
    val aboutLabel: () -> Unit = {},
    /** Apps whose computer has Pilot Light: whether the app's notifications show on this phone, read as the menu opens, and the switch. */
    val notifications: Notifications? = null,
) {
    data class Leave(val owner: String, val action: () -> Unit)

    data class Notifications(val isOn: () -> Boolean, val set: (Boolean) -> Unit)
}

/**
 * Whether the chrome shows, kept outside the view so tests can drive it. An app opens with the
 * pill tucked away; the handle or a pull brings it back, and scrolling or touching the page tucks
 * it away again. Main thread only.
 */
@Stable
class ChromeController(private val store: KeyValueStore, teachesHandle: Boolean = true) {
    var isShown by mutableStateOf(false)
        private set

    /** Whether the one-time tip about the handle is due. A trial app ([teachesHandle] false) never shows it, and leaves it due for the next app: nothing closes it then. */
    var tipDue by mutableStateOf(teachesHandle && !store.getBoolean(TIP_CLOSED_KEY))
        private set

    /** A touch on the page or Back put the tip away for this open: it stays due for the next. */
    var tipAway by mutableStateOf(false)
        private set

    fun putTipAway() {
        tipAway = true
    }

    /** Off for the frame a feedback snapshot takes, so the page is all it shows. */
    var hiddenForSnapshot by mutableStateOf(false)

    /**
     * The handle, or the page pulled down at its top. No haptic either way: design.md keeps them
     * for actions, not for revealing the pill.
     */
    fun reveal(fromHandle: Boolean = true) {
        isShown = true
        if (fromHandle) closeTip()
    }

    fun hide() {
        if (!isShown) return
        isShown = false
    }

    /** The tip was closed, or the handle it teaches was used: it never shows again. */
    fun closeTip() {
        if (!tipDue) return
        tipDue = false
        store.putBoolean(TIP_CLOSED_KEY, true)
    }

    companion object {
        const val TIP_CLOSED_KEY = "chromeTipClosed"
    }
}

/**
 * Turns the page's scrolling and touches into the chrome following them, without taking any
 * (iOS's WebViewObserver): scrolling down 12 dp or tapping the page hides it, pulling down 40 dp
 * past the top of the page brings it back, and scrolling up leaves it as it is. Only the
 * person's own scrolling counts: while a finger is down, and during the fling a drag ends with.
 * Distances are in pixels, times in milliseconds. WebView has no rubber band: a pull past the
 * top is a downward drag that WebView reports as overscrolling the top, which it does only for
 * movement the page left to it, so a map, a canvas or an inner scroller keeps its own drags, as
 * on iOS.
 */
class ChromeGestures(
    density: Float,
    private val touchSlop: Float,
    private val onPull: () -> Unit,
    private val onScrollDown: () -> Unit,
    private val onTap: () -> Unit,
) {
    private val downThreshold = 12 * density
    private val pullThreshold = 40 * density
    private var travel = 0f
    private var touching = false
    private var dragged = false
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var pullFrom: Float? = null
    private var pulled = false
    private var releasedAt: Long? = null

    fun touched(action: Int, x: Float, y: Float, time: Long) {
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                touching = true
                dragged = false
                pulled = false
                downX = x
                downY = y
                lastY = y
                pullFrom = null
                travel = 0f
            }
            MotionEvent.ACTION_MOVE -> {
                lastY = y
                if (abs(x - downX) > touchSlop || abs(y - downY) > touchSlop) dragged = true
                val from = pullFrom ?: return
                if (!pulled && y - from > pullThreshold) {
                    pulled = true
                    travel = 0f
                    onPull()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touching = false
                pullFrom = null
                releasedAt = time
                if (action == MotionEvent.ACTION_UP && !dragged) onTap()
            }
        }
    }

    /** WebView overscrolled the top of the page: the pull counts from where the finger is now. */
    fun overscrolledTop() {
        if (touching && pullFrom == null) pullFrom = lastY
    }

    fun scrolled(old: Int, new: Int, time: Long) {
        // Off the top again, a pull starts over.
        if (new > 0) pullFrom = null
        val flinging = dragged && releasedAt?.let { time - it < FLING_MILLIS } == true
        if (!touching && !flinging) {
            travel = 0f
            return
        }
        if (new <= 0) return
        val delta = (new - old).toFloat()
        // Scrolling up starts the count again.
        travel = if (delta > 0) travel + delta else 0f
        if (travel > downThreshold) {
            travel = 0f
            onScrollDown()
        }
    }

    private companion object {
        /** About as long as a fling scrolls on after the finger lifts. */
        const val FLING_MILLIS = 1_500L
    }
}

/**
 * A pull down from the handle or All apps, which goes back to the launcher (iOS's PullsDown):
 * it starts once one finger passes the touch slop going more down than sideways, and from then
 * the app follows it down, unless it doesn't [follow]. Letting go goes home when where the finger
 * would come to rest, a flick projected as iOS projects one, is 120 dp down and more down than
 * sideways. A finger held still before it lifts flicks nothing (Compose's VelocityTracker). Any
 * other way the finger goes, the touch is the view's own. Pixels and milliseconds.
 */
class HandlePull(density: Float, private val touchSlop: Float, private val follow: Boolean = true) {
    private val home = 120 * density
    private var dx = 0f
    private var dy = 0f
    private var setOff = false
    private val velocity = VelocityTracker()

    /** Whether this touch is a pull, and so no tap. */
    var pulling = false
        private set

    /** How far down the app follows the finger. */
    val offset: Float get() = if (pulling && follow) maxOf(0f, dy) else 0f

    fun down(time: Long) = velocity.addPosition(time, Offset.Zero)

    /** The finger moved by ([x], [y]) since its last move: whether the pull has the touch. */
    fun moved(x: Float, y: Float, time: Long): Boolean {
        dx += x
        dy += y
        velocity.addPosition(time, Offset(dx, dy))
        if (!setOff && dx * dx + dy * dy >= touchSlop * touchSlop) {
            setOff = true
            pulling = dy > abs(dx)
        }
        return pulling
    }

    /** The finger lifted: whether the app goes home. */
    fun lifted(time: Long): Boolean {
        if (!pulling) return false
        velocity.addPosition(time, Offset(dx, dy))
        val flick = velocity.calculateVelocity()
        val restX = dx + flick.x * GLIDE_SECONDS
        val restY = dy + flick.y * GLIDE_SECONDS
        return restY > abs(restX) && restY > home
    }

    private companion object {
        /** How far a flick carries on, per point a second, at iOS's normal deceleration: 0.998 a millisecond. */
        const val GLIDE_SECONDS = 0.998f / (1 - 0.998f) / 1000
    }
}

/** How far down the open app follows a pull from its handle or All apps ([pullsHome]), in pixels: AppHostView moves it by [offset]. */
@Stable
class AppPull(private val scope: CoroutineScope) {
    var offset by mutableFloatStateOf(0f)
        private set

    private var settling: Job? = null

    fun follow(to: Float) {
        settling?.cancel()
        offset = to
    }

    /** Back up: springing back from a pull that let go short, or going [home], up into its icon as the app zooms there (AppLayer). */
    fun settle(home: Boolean) {
        settling?.cancel()
        if (offset == 0f) return
        val curve: AnimationSpec<Float> = if (home) tween(APP_ZOOM_MILLIS, easing = FastOutSlowInEasing) else spring(stiffness = Spring.StiffnessMediumLow)
        settling = scope.launch { animate(offset, 0f, animationSpec = curve) { value, _ -> offset = value } }
    }
}

@Composable
fun rememberAppPull(): AppPull {
    val scope = rememberCoroutineScope()
    return remember { AppPull(scope) }
}

/**
 * A pull down from here goes [home] ([HandlePull]), the open app following the finger through
 * [pull]. With Remove animations on, a swipe goes home without following. It takes the touch
 * only once it's a pull, so a tap stays the view's own. A second finger or a cancelled touch
 * springs back.
 */
internal fun Modifier.pullsHome(pull: AppPull, home: () -> Unit): Modifier = pointerInput(pull, home) {
    awaitEachGesture {
        val first = awaitFirstDown(requireUnconsumed = false)
        val gesture = HandlePull(density, viewConfiguration.touchSlop, follow = ValueAnimator.areAnimatorsEnabled())
        gesture.down(first.uptimeMillis)
        var goes = false
        try {
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == first.id }
                if (change == null || event.changes.count { it.pressed } > 1) break
                if (!change.pressed) {
                    // A cancelled touch comes as a lift that starts out taken.
                    goes = !change.isConsumed && gesture.lifted(change.uptimeMillis)
                    if (gesture.pulling) change.consume()
                    break
                }
                // Moves as the finger made them, though the app under it moves along.
                val moved = change.positionChange()
                if (gesture.moved(moved.x, moved.y, change.uptimeMillis)) {
                    change.consume()
                    pull.follow(gesture.offset)
                }
            }
        } finally {
            if (gesture.pulling) pull.settle(home = goes)
        }
        if (goes) home()
    }
}

/**
 * An app's web view, which also says when it overscrolls the top of its page (see
 * [ChromeGestures]): WebView reports that only through this override. It notes when the
 * person last touched the page, which tells their changes from the page's own (see
 * AppPage.refused), and when they last tapped it or pressed a key on it, which tells their
 * trips from the page's own (see PageEdges.trip).
 */
class PageWebView @JvmOverloads constructor(context: Context, attributes: AttributeSet? = null) : WebView(context, attributes) {
    var onOverscrollTop: (() -> Unit)? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    /** Where the touch going on went down, or null once it has moved past the slop, had a second finger, or began under one of Ovenlight's own surfaces. */
    private var down: Pair<Float, Float>? = null

    /**
     * [SystemClock.elapsedRealtime] at the person's last tap or key on the page, if any: a touch
     * that came up within the touch slop of where it went down (a scroll or fling never does), or
     * Enter, Space or the center button reaching it. None while one of Ovenlight's own surfaces is
     * over it ([OvenlightCovers]). Read off the main thread too (PageEdges.mainFrameRequested).
     */
    @Volatile
    var lastTap: Long? = null
        private set

    /** The person tapped the page or pressed a key on it under [AppPage.TOUCH_WINDOW_MILLIS] ago ([lastTap]). */
    fun tapped(): Boolean = lastTap?.let { SystemClock.elapsedRealtime() - it < AppPage.TOUCH_WINDOW_MILLIS } == true

    /**
     * [SystemClock.elapsedRealtime] at the person's last touch on the page, a scroll included, if any: none while one of
     * Ovenlight's own surfaces is over it ([OvenlightCovers]). Elapsed time runs on while the phone
     * sleeps, so a touch before it slept is old once it wakes; compare it only with that clock.
     */
    var lastTouch: Long? = null
        private set

    /**
     * Up by one as the view moves to a page (a new one, a reload, or the page's own move within
     * its history) and as a notification's tap asks it for one (AppPage.open): a keyboard comes
     * back after the unlock only to the page it was up on ([LockGate]).
     */
    var pageChanges = 0

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (OvenlightCovers.up) {
            down = null
        } else {
            val now = SystemClock.elapsedRealtime()
            lastTouch = now
            val start = down
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> down = event.x to event.y
                MotionEvent.ACTION_MOVE -> if (start != null && !withinSlop(start, event)) down = null
                MotionEvent.ACTION_UP -> if (start != null && withinSlop(start, event)) lastTap = now
                else -> down = null
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private fun withinSlop(start: Pair<Float, Float>, event: MotionEvent): Boolean =
        abs(event.x - start.first) <= touchSlop && abs(event.y - start.second) <= touchSlop

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // On its down too, since Chromium follows a link on Enter's down, before its up arrives.
        if (!OvenlightCovers.up && event.keyCode in ACTIVATING_KEYS && event.repeatCount == 0) lastTap = SystemClock.elapsedRealtime()
        return super.dispatchKeyEvent(event)
    }

    override fun onOverScrolled(scrollX: Int, scrollY: Int, clampedX: Boolean, clampedY: Boolean) {
        super.onOverScrolled(scrollX, scrollY, clampedX, clampedY)
        if (clampedY && scrollY <= 0) onOverscrollTop?.invoke()
    }

    private companion object {
        /** The keys that follow a focused link or press a focused button. */
        val ACTIVATING_KEYS = setOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DPAD_CENTER)
    }
}

/**
 * The colors each app paints behind the status bar and behind its page, remembered per
 * appearance from its last showing, so the next launch starts in them. A first launch starts
 * plain, so the manifest's theme color never stands in.
 */
class StatusBarTint(private val store: KeyValueStore) {
    /** The header from the page's last showing in this appearance. */
    fun color(app: WebApp, dark: Boolean): Color? = store.getString(key(app, dark))?.let(::themeColor)

    /** The page's background as `#rrggbb`, which a later open starts in, or null before one has shown. */
    fun background(app: WebApp, dark: Boolean): String? = store.getString(backgroundKey(app, dark))

    /** Saves the background [PageLook] read from the page, when it is a color that is mostly opaque. */
    fun rememberBackground(css: String?, app: WebApp, dark: Boolean) {
        val hex = css?.let(::opaqueHex) ?: return
        store.putString(backgroundKey(app, dark), hex)
    }

    /**
     * Saves what a page that showed looked like: its header and background, and, for either it
     * paints as something other than a color, nothing, with what was saved before removed, so
     * the next open starts on the plain background as a first open does.
     */
    fun remember(look: PageLook, app: WebApp, dark: Boolean) {
        if (look.unknown.header) store.remove(key(app, dark)) else remember(look.header, app, dark)
        if (look.unknown.background) store.remove(backgroundKey(app, dark)) else rememberBackground(look.background, app, dark)
    }

    /** Saves the header color [PageLook] read from the page, when it is a color that is mostly opaque. */
    fun remember(css: String?, app: WebApp, dark: Boolean) {
        val hex = css?.let(::opaqueHex) ?: return
        store.putString(key(app, dark), hex)
    }

    fun forget(app: WebApp) {
        for (dark in listOf(false, true)) {
            store.remove(key(app, dark))
            store.remove(backgroundKey(app, dark))
        }
    }

    companion object {
        private fun key(app: WebApp, dark: Boolean) = "statusBarTint.${app.id.toString().uppercase()}.${if (dark) "dark" else "light"}"
        private fun backgroundKey(app: WebApp, dark: Boolean) = "pageBackground.${app.id.toString().uppercase()}.${if (dark) "dark" else "light"}"

        private val rgb = Regex("""^rgba?\(\s*([\d.]+)\s*,\s*([\d.]+)\s*,\s*([\d.]+)\s*(?:,\s*([\d.]+)\s*)?\)$""")

        /** `#rrggbb` for a CSS color as Chromium writes one (`#rrggbb`, `rgb()` or `rgba()`) with alpha over 0.5, else null. */
        fun opaqueHex(css: String): String? {
            val (channels, alpha) = rgba(css) ?: return null
            if (alpha <= 0.5) return null
            return "#" + channels.joinToString("") { "%02x".format(it) }
        }

        /** The channels, 0 to 255, and the alpha of a CSS color as Chromium writes one (`#rrggbb`, `rgb()` or `rgba()`), else null. */
        fun rgba(css: String): Pair<List<Int>, Double>? {
            val text = css.trim().lowercase()
            if (Regex("^#[0-9a-f]{6}$").matches(text)) return (0..2).map { text.substring(1 + it * 2, 3 + it * 2).toInt(16) } to 1.0
            val match = rgb.matchEntire(text) ?: return null
            val alpha = match.groupValues[4].takeIf { it.isNotEmpty() }?.toDoubleOrNull() ?: 1.0
            return (1..3).map { match.groupValues[it].toDoubleOrNull()?.toInt()?.coerceIn(0, 255) ?: return null } to alpha
        }
    }
}

/**
 * What Ovenlight reads of a page, in one script: whether its viewport asks for
 * `viewport-fit=cover` (iOS's WebCoordinator.coverScript), its header color and its background.
 * CSS colors, as Chromium writes them. A page that paints neither has the one its canvas is
 * painted in ([decoded]).
 */
data class PageLook(val cover: Boolean = true, val header: String? = null, val background: String? = null, val unknown: Unknown = Unknown()) {
    /** Which of the page's colors it paints as something other than a color, so they can't be known. */
    data class Unknown(val header: Boolean = false, val background: Boolean = false)

    companion object {
        /**
         * The viewport is the last viewport meta's. The header is what WebKit gives iOS as the
         * page's theme color, else what the page paints at its top: the first `theme-color` whose
         * `media` matches, read through a canvas so any CSS color comes back as `#rrggbb` or
         * `rgba()` without touching the page's DOM, else what the page paints at the top center.
         * What it paints at a point is read through every layer there, topmost first, and then
         * `html` and `body`, whose backgrounds reach the canvas wherever their boxes end. A layer
         * counts at the top only when its box, clipped to the viewport, spans at least 80 percent
         * of the viewport's width, and in the middle only when it covers at least half of the
         * viewport's area, what sits inside an SVG measured as that SVG. One too small to be a
         * background is passed over whole. Of the layers that count, it is the first mostly opaque
         * background color, or "not one color" for replaced content (a canvas,
         * video, image, SVG or frame) or a background image, a gradient among them. A layer drawn
         * under half opaque, its opacity times its parents', is passed over, and one with
         * `pointer-events: none` is past seeing. For the
         * header, a linear gradient is its first stop when that is mostly opaque (only a
         * direction, an angle or a color space comes before it), and past
         * anything else that isn't one color the read goes on for the color declared behind it.
         * With none, past such a thing, on a page that declares no color scheme, the header is
         * unknown: the band takes the plain background and nothing is remembered for it, since the
         * canvas there is only WebView's default. The background is what the page paints in the
         * middle of the screen, and "not one color" there makes it unknown: nothing is remembered
         * for it, and the chrome shows the plain background ([unknown]). Any color
         * past sRGB's range (Chromium keeps `color(display-p3 …)` or `oklch()` as written) is
         * drawn on the canvas, which is sRGB, and its nearest sRGB color read back. With none,
         * the canvas shows: dark when the root's color scheme is (its `color-scheme`, else the
         * first valid `color-scheme` meta, with dark used when it is the only one listed or the
         * one preferred). That claim is checked against the text that sits on the canvas itself,
         * which the walk only then looks for ([read]): what paints behind a dark app can be
         * something the walk can't see, such as a pseudo-element, and its light text says so.
         *
         * The page shares this script's world and can replace anything it calls, so what comes back
         * is checked with operators alone: a color over 128 characters, or anything but a string,
         * is none. WebView copies the answer into Ovenlight's own process, where a page's endless
         * "color" ran it out of memory.
         */
        val script: String = lookScript(textCheck = true)

        /**
         * [script] without the text check, for the wait for a page to show ([readyToShow]), which
         * reads it every 50 ms and asks only whether the background is the remembered one, so a
         * long page's text walk never runs in it. What is remembered comes from [script].
         */
        val revealScript: String = lookScript(textCheck = false)

        /** The look script, which looks for the text on a claimed canvas only with [textCheck]. */
        private fun lookScript(textCheck: Boolean): String = """(() => {
  const ctx = document.createElement("canvas").getContext("2d");
  const srgb = c => {
    if (typeof c !== "string" || c.length > 128 || /^(#|rgba?\()/.test(c)) return c;
    ctx.clearRect(0, 0, 1, 1); ctx.fillStyle = c; ctx.fillRect(0, 0, 1, 1);
    const [r, g, b, a] = ctx.getImageData(0, 0, 1, 1).data;
    return `rgba(${'$'}{r}, ${'$'}{g}, ${'$'}{b}, ${'$'}{a / 255})`;
  };
  let header = null;
  for (const meta of document.querySelectorAll('meta[name="theme-color" i]')) {
    const media = meta.getAttribute("media");
    if (media && !matchMedia(media).matches) continue;
    ctx.fillStyle = "#010203"; ctx.fillStyle = meta.content.trim();
    if (ctx.fillStyle !== "#010203" || /^#010203$/i.test(meta.content.trim())) { header = ctx.fillStyle; break; }
  }
  const opaque = c => typeof c === "string" && (c[0] === "#" || !/^rgba\(/.test(c) || +/([\d.]+)\)$/.exec(c)?.[1] > 0.5);
  const fill = style => (c => opaque(c) ? c : null)(srgb(style.backgroundColor));
  // What one layer paints: a mostly opaque color, "unknown" for anything that isn't one color
  // (replaced content or a background image), or null.
  const layer = e => {
    const style = getComputedStyle(e);
    return /^(canvas|video|img|svg|iframe|embed|object)$/i.test(e.tagName) || style.backgroundImage !== "none" ? "unknown" : fill(style);
  };
  // An element as drawn, worked out once each: its opacity times its parents', and whether it or
  // one of them paints a background (a mostly opaque color or any image).
  const drawn = new Map();
  const under = e => {
    if (!e || e.nodeType !== 1) return { opacity: 1, paints: false };
    let d = drawn.get(e);
    if (!d) {
      const s = getComputedStyle(e), up = under(e.parentElement ?? e.getRootNode().host);
      d = { opacity: up.opacity * +s.opacity, paints: up.paints || s.backgroundImage !== "none" || fill(s) !== null };
      drawn.set(e, d);
    }
    return d;
  };
  // An element's box clipped to the viewport, as [width, height]. What sits inside an SVG is
  // measured as the outermost SVG. The viewport is innerWidth by innerHeight, which a page without
  // a doctype keeps too, where the root's client box is the page's own.
  const vw = innerWidth, vh = innerHeight;
  const box = e => {
    let r = e;
    for (let s = e.closest("svg"); s; s = s.parentElement?.closest("svg")) r = s;
    const b = r.getBoundingClientRect();
    return [Math.max(0, Math.min(b.right, vw) - Math.max(b.left, 0)), Math.max(0, Math.min(b.bottom, vh) - Math.max(b.top, 0))];
  };
  // Every layer at a point big enough to be a background there (counts), topmost first, then
  // html and body, whose backgrounds reach the canvas wherever their boxes end, less any drawn
  // under half opaque. Layers with pointer-events: none are past seeing.
  const stack = (y, counts) => {
    const root = document.documentElement, body = document.body;
    return [...document.elementsFromPoint(innerWidth / 2, y)].filter(e => e !== root && e !== body).slice(0, 64).filter(counts).concat(root, body ?? [])
      .filter(e => !(under(e).opacity < 0.5));
  };
  // At the top, a layer at least 80 percent of the viewport wide, as a centered app column is on
  // the widest phones. In the middle, one covering at least half of it.
  const wide = e => box(e)[0] >= 0.8 * vw;
  const big = e => { const [w, h] = box(e); return w * h * 2 >= vw * vh; };
  // The text that sits on the canvas itself, which says whether the canvas is what shows there:
  // each color with the length of its text, trimmed, over the first 300 nodes of visible text
  // (open shadow roots included, at least half opaque as drawn, past text that takes no room)
  // that nothing under them paints behind. At most 5000 nodes are visited, and nothing in a
  // script, style, noscript or svg is. Chromium's computed -webkit-text-fill-color is always a color, the text's own
  // where none is set.
  const onCanvas = () => {
    const lengths = new Map(), roots = [document.documentElement];
    let counted = 0, visited = 0;
    while (roots.length > 0 && counted < 300 && visited < 5000) {
      const walk = document.createTreeWalker(roots.shift(), NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT,
        n => n.matches?.("script, style, noscript, svg") ? NodeFilter.FILTER_REJECT : NodeFilter.FILTER_ACCEPT);
      for (let n = walk.currentNode; n && counted < 300 && visited < 5000; n = walk.nextNode()) {
        visited += 1;
        if (n.nodeType !== 3) { if (n.shadowRoot) roots.push(n.shadowRoot); continue; }
        const length = n.data.trim().length, e = n.parentElement;
        if (length === 0 || !e || e.getClientRects().length === 0) continue;
        const s = getComputedStyle(e), d = under(e);
        if (s.visibility !== "visible" || d.opacity < 0.5) continue;
        counted += 1;
        if (d.paints) continue;
        const c = srgb(s.webkitTextFillColor || s.color);
        if (typeof c === "string" && c.length <= 128 && (lengths.has(c) || lengths.size < 32)) lengths.set(c, (lengths.get(c) ?? 0) + length);
      }
    }
    return [...lengths];
  };
  // The band: a linear gradient counts as its first stop, when mostly opaque; past anything else
  // that isn't one color, the color declared behind it.
  const stop = e => {
    const g = getComputedStyle(e).backgroundImage;
    const m = typeof g === "string" && g.length <= 1024 ? /^linear-gradient\((?:(?:to\s[a-z\s]+|-?[\d.]+[a-z]+)?(?:\s*in\s[a-z\s-]+)?,\s*)?([a-z-]+\([^()]*\))/i.exec(g) : null;
    const c = m && srgb(m[1]);
    return opaque(c) ? c : null;
  };
  let passed = false, band = null;
  for (const e of stack(0, wide)) {
    const p = layer(e);
    if (p === "unknown") { passed = true; band = stop(e) ?? fill(getComputedStyle(e)); } else band = p;
    if (band) break;
  }
  const background = stack(innerHeight / 2, big).map(layer).find(p => p) ?? null;
  // Where nothing painted was found, the canvas is claimed, and only then is the text checked.
  const claimed = ${if (textCheck) "(!header && !band && !passed) || !background" else "false"};
  const known = c => c === "unknown" ? null : c;
  const own = getComputedStyle(document.documentElement).colorScheme;
  const meta = [...document.querySelectorAll('meta[name="color-scheme" i]')].map(m => m.content.trim()).find(c => CSS.supports("color-scheme", c));
  // Chromium matches a meta's keywords in any case, and its content comes back as written.
  const schemes = (own && own !== "normal" ? own : meta ?? "").toLowerCase().split(/\s+/);
  const dark = schemes.includes("dark") && (!schemes.includes("light") || matchMedia("(prefers-color-scheme: dark)").matches);
  const declared = !!((own && own !== "normal") || meta !== undefined);
  const viewport = [...document.querySelectorAll('meta[name="viewport" i]')].pop();
  const navigation = performance.getEntriesByType("navigation")[0];
  const down = navigation?.responseStatus === 502 && document.contentType === "text/plain";
  const color = c => typeof c === "string" && c.length <= 128 ? c : null;
  // Content the first paint can miss: form controls, frames and embeds that take up room, in open shadow roots too.
  const sized = root => [...root.querySelectorAll("input, textarea, select, button, iframe, embed, object")]
      .some(e => { const r = e.getBoundingClientRect(); return r.width > 0 && r.height > 0; }) ||
    [...root.querySelectorAll("*")].some(e => e.shadowRoot && sized(e.shadowRoot));
  const contentful = () => { try { return sized(document) === true; } catch { return false; } };
  return { cover: /viewport-fit\s*=\s*cover/i.test(viewport?.content ?? "") === true,
    header: color(srgb(header) ?? band), background: color(known(background)), darkCanvas: dark === true, down: down === true,
    headerUnknown: !header && !band && passed && !declared, backgroundUnknown: background === "unknown",
    declared: declared === true, canvasText: claimed ? onCanvas() : [],
    blank: location.href === "about:blank",
    painted: document.contentType !== "text/html" || performance.getEntriesByName("first-contentful-paint").length > 0 || contentful(),
    waited: navigation?.loadEventEnd > 0 && performance.now() - navigation.loadEventEnd >= $REVEAL_CAP_MILLIS };
})()"""

        /**
         * Whether the page the script read has content on screen: its first contentful paint,
         * which text, an image, a canvas, a video or an SVG makes, and a blank document doesn't,
         * or a form control, frame or embed that takes up room, which the first paint can miss,
         * in an open shadow root too. A main document that isn't HTML, such as an image or plain
         * text, waits for nothing. A screen drawn by CSS alone, such as a gradient, waits out
         * [REVEAL_CAP_MILLIS].
         */
        fun hasPainted(result: String?): Boolean = flag(result, "painted")

        /**
         * Whether the page the script read can show: it has content on screen, and its background
         * is the [remembered] one within a few levels a channel, when the app has one, so a page
         * that turns dark by script shows already dark. Past [REVEAL_CAP_MILLIS] from its load, by
         * its own clock, it shows as it is.
         */
        fun readyToShow(result: String?, remembered: String?): Boolean {
            if (flag(result, "waited")) return true
            if (!hasPainted(result)) return false
            val want = remembered?.let(StatusBarTint::opaqueHex) ?: return true
            val look = read(result) ?: return false
            if (look.unknown.background) return true
            val painted = look.background?.let(StatusBarTint::opaqueHex) ?: return false
            return (0..2).all { channel ->
                val at = 1 + channel * 2
                kotlin.math.abs(want.substring(at, at + 2).toInt(16) - painted.substring(at, at + 2).toInt(16)) <= BACKGROUND_TOLERANCE
            }
        }

        /** How far apart, in levels of 255 a channel, a painted background may be from the remembered one and still match. */
        private const val BACKGROUND_TOLERANCE = 12

        /**
         * Whether the script read the view's first, empty document: WebView finishes a first
         * navigation another replaced before it committed, such as a reload while the start page
         * is on its way, and the one that replaced it finishes in turn.
         */
        fun isBlank(result: String?): Boolean = flag(result, "blank")

        /**
         * Whether the page the script read is a plain-text 502, the connector's answer for an app
         * that isn't running (see [AppLoadGate.appIsDown]): WebView shows that page, and may finish
         * it before it reports the error. A script can't read the connector's code, so an app's
         * own plain-text 502 first page counts too.
         */
        fun appIsDown(result: String?): Boolean = flag(result, "down")

        private fun flag(result: String?, name: String): Boolean {
            val fields = result?.let { runCatching { parseJSON(it) as? JsonObject }.getOrNull() }
            return (fields?.get(name) as? JsonPrimitive)?.booleanOrNull == true
        }

        /**
         * The canvas under a page that paints nothing: Chromium's under a dark color scheme, else
         * the web view's own background, which is always white ([AppPage.remembered]).
         */
        const val DARK_CANVAS = "#121212"
        const val LIGHT_CANVAS = "#ffffff"

        /**
         * The script's answer, a JSON object; anything else is a page that didn't ask to cover the
         * screen. A page that paints nothing at its top, and has no theme color, has its canvas
         * there: white unless its color scheme is dark.
         */
        fun decoded(result: String?): PageLook = read(result) ?: PageLook(cover = false)

        /**
         * The script's answer, or null for anything but a JSON object, such as a view that went
         * first. Where the page claimed its canvas, the canvas filled in is the one its text on
         * the canvas is checked against, in the same call: when at least half of that text, by
         * length, has a contrast under 3 with it, the claim is false, and that answer "not one
         * color" ([Unknown]). With no such text, the claim stands.
         */
        fun read(result: String?): PageLook? {
            val fields = result?.let { runCatching { parseJSON(it) as? JsonObject }.getOrNull() } ?: return null
            fun text(name: String) = (fields[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            val canvas = if ((fields["darkCanvas"] as? JsonPrimitive)?.booleanOrNull == true) DARK_CANVAS else LIGHT_CANVAS
            fun bool(name: String) = (fields[name] as? JsonPrimitive)?.booleanOrNull == true
            // Where the page claimed the canvas, text on it that mostly wouldn't read there says
            // something the walk can't see paints behind it: a claim that fails is not one color,
            // and at the top, one passed, so the band is plain unless the page declares a color scheme.
            val texts = (fields["canvasText"] as? JsonArray)?.take(32)?.mapNotNull { pair ->
                val (color, length) = (pair as? JsonArray)?.takeIf { it.size == 2 }?.map { it as? JsonPrimitive } ?: return@mapNotNull null
                val reads = color?.takeIf { it.isString }?.contentOrNull?.let { readsOn(it, canvas) } ?: return@mapNotNull null
                reads to (length?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 }?.coerceAtMost(1L shl 40) ?: return@mapNotNull null)
            }.orEmpty()
            val total = texts.sumOf { it.second }
            val unread = total > 0 && texts.sumOf { (reads, length) -> if (reads) 0L else length } * 2 >= total
            val unknown = Unknown(
                header = bool("headerUnknown") || (unread && text("header") == null && !bool("declared")),
                background = bool("backgroundUnknown") || (unread && text("background") == null),
            )
            return PageLook(
                (fields["cover"] as? JsonPrimitive)?.booleanOrNull == true,
                text("header") ?: canvas.takeUnless { unknown.header },
                text("background") ?: canvas.takeUnless { unknown.background },
                unknown,
            )
        }
    }
}

/**
 * Whether text in [css] reads on [canvas] (`#rrggbb`): drawn over it, a contrast ratio of 3 or
 * more. A color under half opaque, or one that isn't a color as Chromium writes one, says
 * nothing (null).
 */
internal fun readsOn(css: String, canvas: String): Boolean? {
    val (text, alpha) = StatusBarTint.rgba(css)?.takeIf { css.length <= 128 } ?: return null
    val (under, _) = StatusBarTint.rgba(canvas) ?: return null
    if (alpha < 0.5) return null
    val a = alpha.coerceAtMost(1.0)
    val drawn = Color(red = ((text[0] * a + under[0] * (1 - a)) / 255).toFloat(), green = ((text[1] * a + under[1] * (1 - a)) / 255).toFloat(), blue = ((text[2] * a + under[2] * (1 - a)) / 255).toFloat())
    val lum = listOf(drawn.luminance(), Color(under[0], under[1], under[2]).luminance())
    return (lum.max() + 0.05f) / (lum.min() + 0.05f) >= 3f
}

/** Whether dark marks read better than light ones on this color: lighter than where black and white contrast with it equally. */
fun Color.isLight(): Boolean = luminance() > 0.179f

/**
 * The app's remembered header color in the current appearance, for the band at the top until its
 * first page loads. Read again while the page is [covered], as [rememberPageBackground] is.
 */
@Composable
fun rememberStatusBarTint(app: WebApp, covered: Boolean): Color? {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val tint = remember { StatusBarTint(PreferencesStore(context)) }
    val kept = remember(app.id, dark) { mutableStateOf(tint.color(app, dark)) }
    if (covered) tint.color(app, dark).let { if (it != kept.value) kept.value = it }
    return kept.value
}

/**
 * The app's remembered page background in the current appearance, as `#rrggbb`, which a later
 * open starts in. Read again while the page is [covered], as when it goes back under its cover
 * after showing and being remembered, and kept as it shows, so a leaving cover never changes color.
 */
@Composable
fun rememberPageBackground(app: WebApp, covered: Boolean): String? {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val tint = remember { StatusBarTint(PreferencesStore(context)) }
    val kept = remember(app.id, dark) { mutableStateOf(tint.background(app, dark)) }
    // Written only when it differs, so the composition this changes it in is the only one more.
    if (covered) tint.background(app, dark).let { if (it != kept.value) kept.value = it }
    return kept.value
}

/**
 * Back in an open app goes back in the page while it can. Otherwise the app closes, shrinking
 * toward the launcher and rounding its corners as the gesture moves (predictive back); a
 * cancelled gesture springs back. The returned progress, 0 to 1, drives [backShrink].
 */
@Composable
fun rememberAppBack(canGoBack: () -> Boolean, goBack: () -> Unit, close: () -> Unit): () -> Float {
    val progress = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    PredictiveBackHandler { events ->
        if (canGoBack()) {
            events.collect {}
            goBack()
            return@PredictiveBackHandler
        }
        try {
            events.collect { progress.snapTo(LinearOutSlowInEasing.transform(it.progress)) }
            // Stays shrunk: the app layer's own exit carries it on into the launcher.
            close()
        } catch (cancelled: CancellationException) {
            scope.launch { progress.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) }
            throw cancelled
        }
    }
    return { progress.value }
}

/** The open app as a back gesture shrinks it toward [origin], its icon: to 0.9, its corners rounding to 28 dp. */
fun Modifier.backShrink(progress: () -> Float, origin: TransformOrigin): Modifier = graphicsLayer {
    val p = progress()
    transformOrigin = origin
    scaleX = 1 - 0.1f * p
    scaleY = 1 - 0.1f * p
    shape = RoundedCornerShape(28.dp * p)
    clip = p > 0
}

/**
 * Whether a screen is shown, as a transition Back can scrub: shows and hides with [shown] along
 * [screenCurve], and [ScreenBack] seeks it while a back gesture moves.
 */
@Composable
fun rememberScreenShown(shown: Boolean): SeekableTransitionState<Boolean> {
    val state = remember { SeekableTransitionState(shown) }
    LaunchedEffect(shown) { state.animateTo(shown, screenCurve) }
    return state
}

/**
 * Back on a screen while it's [shown], with the predictive back preview Navigation gives its
 * screens: the gesture runs the screen's own exit as it moves, letting go calls [back] (which
 * hides it, finishing that exit), and a cancelled gesture brings it back. A screen closed some
 * other way mid-gesture also cancels it, and then finishes going.
 */
@Composable
fun ScreenBack(state: SeekableTransitionState<Boolean>, shown: Boolean, back: () -> Unit) {
    val scope = rememberCoroutineScope()
    val stillShown by rememberUpdatedState(shown)
    PredictiveBackHandler(shown) { events ->
        try {
            events.collect { state.seekTo(it.progress, targetState = false) }
            back()
        } catch (cancelled: CancellationException) {
            scope.launch { state.animateTo(stillShown, screenCurve) }
            throw cancelled
        }
    }
}

private const val SCREEN_MILLIS = 350

/**
 * How a screen slides: linear in its transition, so a back gesture scrubbing it keeps the
 * screen under the finger. Opening, closing and letting go run that transition along
 * [screenCurve] instead.
 */
fun <T> screenTween(): FiniteAnimationSpec<T> = tween(SCREEN_MILLIS, easing = LinearEasing)

internal val screenCurve: FiniteAnimationSpec<Float> = tween(SCREEN_MILLIS, easing = FastOutSlowInEasing)

/** Whether TalkBack (or another touch exploration service) is on, kept current. */
@Composable
private fun rememberTouchExploration(): Boolean {
    val manager = LocalContext.current.getSystemService(AccessibilityManager::class.java)
    var enabled by remember { mutableStateOf(manager?.isTouchExplorationEnabled == true) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled = it }
        manager?.addTouchExplorationStateChangeListener(listener)
        onDispose { manager?.removeTouchExplorationStateChangeListener(listener) }
    }
    return enabled
}

/**
 * The open app's only native chrome: a small floating toolbar at the top with the way home and
 * the app's menu, tucked up under the status bar while the person uses the app, leaving a small
 * handle in the band just below it. With TalkBack on it stays put and the handle never shows.
 * Remove animations zeroes Compose's durations, so then it comes and goes at once.
 */
@Composable
fun AppChrome(
    app: WebApp,
    icon: Bitmap?,
    isLoaded: Boolean,
    actions: AppChromeActions,
    controller: ChromeController,
    /** The color under the handle, which takes the tone that reads on it. */
    header: Color,
    /** What the chrome says of the copy on screen, or of calls that can't reach the computer. */
    label: CopyLabel? = null,
    /** A cover is under the handle: the tip, which would sit on it, waits for the page. */
    tipWaits: Boolean = false,
    touchExploration: Boolean = rememberTouchExploration(),
    /** How far down a pull from the handle or All apps has the open app. */
    pull: AppPull = rememberAppPull(),
) {
    // The tip teaches the handle, so it shows only on the handle, once the page has loaded: never
    // with TalkBack, which never needs the handle, nor over a cover, so it comes in once the
    // cover's fade has ended. The pill brought back another way takes it away, and it stays due.
    val tipShows = controller.tipDue && !controller.tipAway && isLoaded && !controller.isShown && !touchExploration && !tipWaits
    // Gone at once for the frame a snapshot takes, mid-animation or not. Back, it shows as it
    // was without animating in: AnimatedVisibility doesn't animate what is visible from the start.
    if (controller.hiddenForSnapshot) return
    Box(
        Modifier.fillMaxSize().windowInsetsPadding(chromeTop.union(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)))
            // TalkBack reaches the way home and the menu before the page under them.
            .semantics { isTraversalGroup = true; traversalIndex = -1f },
    ) {
        AnimatedVisibility(
            visible = controller.isShown || touchExploration,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 4.dp, start = 16.dp, end = 16.dp),
            enter = slideInVertically(spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow)) { -it } + fadeIn() +
                scaleIn(initialScale = 0.6f, transformOrigin = TransformOrigin(0.5f, 0f)),
            exit = slideOutVertically { -it } + fadeOut() + scaleOut(targetScale = 0.6f, transformOrigin = TransformOrigin(0.5f, 0f)),
        ) {
            // The menu keeps the reader's text size; the pill caps it.
            val reader = LocalDensity.current
            CappedFontScale { Pill(app, icon, actions, reader, label, pull) }
        }
        AnimatedVisibility(
            visible = !controller.isShown && !touchExploration,
            modifier = Modifier.align(Alignment.TopCenter),
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            HandleTip(tipShows, tagged = label != null, close = controller::closeTip, putAway = controller::putTipAway) { ChromeHandle(header, label, pull, actions.home) { controller.reveal() } }
        }
    }
}

/**
 * The one-time tip, pointing up at the tucked handle while it [shows], its caret [handleTipTop]
 * under the handle's mark or tag ([tagged]). Tapping the handle or Got it ([close]) closes it for
 * good; Back, or a touch on the page, puts it away for this open ([putAway]), still due. It sits
 * in the chrome's own window rather than a popup, so a keyboard reaches Got it after the handle,
 * and the tip takes no focus as it appears. Its top reaches into the handle's 48 dp target, and
 * the handle lies over it, so a tap there is still the handle's. Where the largest text runs past
 * the window's foot, as on its side, the tip scrolls above the navigation bar.
 */
@Composable
private fun HandleTip(shows: Boolean, tagged: Boolean, close: () -> Unit, putAway: () -> Unit, handle: @Composable () -> Unit) {
    Box(contentAlignment = Alignment.TopCenter) {
        Box(Modifier.zIndex(1f)) { handle() }
        AnimatedVisibility(
            shows,
            Modifier.padding(top = handleTipTop(chromeBand, tagged), start = 16.dp, end = 16.dp).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)),
            enter = fadeIn(), exit = fadeOut(),
        ) {
            // Composed only while the tip shows: a page raises nothing over it, as over Ovenlight's
            // other surfaces, and Back puts it away before anything else, as the latest to ask.
            CoversPage()
            BackHandler(shows, putAway)
            RichTip(close)
        }
    }
}

/**
 * Material's rich tooltip, in its shape, type roles and spacing (Tooltip.kt in material3 1.4.0),
 * with its caret pointing up, in [cardColor]: Material's fill all but vanishes on a light page.
 * RichTooltip itself draws only inside a TooltipBox's popup.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RichTip(close: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val colors = TooltipDefaults.richTooltipColors(titleContentColor = scheme.onSurface, contentColor = scheme.onSurfaceVariant)
    // A card raised off any page, light or dark, its caret and shadow one outline with it.
    Surface(
        shape = TipShape(TooltipDefaults.richTooltipContainerShape),
        color = cardColor,
        shadowElevation = 3.dp,
        modifier = Modifier.widthIn(min = 40.dp, max = TooltipDefaults.richTooltipMaxWidth).heightIn(min = 24.dp),
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(top = TooltipDefaults.caretSize.height).padding(horizontal = 16.dp)) {
            Text(
                stringResource(R.string.chrome_tip_title), Modifier.paddingFromBaseline(top = 28.dp),
                color = colors.titleContentColor, style = MaterialTheme.typography.titleSmall,
            )
            Text(
                stringResource(R.string.chrome_tip_body), Modifier.paddingFromBaseline(top = 24.dp),
                color = colors.contentColor, style = MaterialTheme.typography.bodyMedium,
            )
            // At the end, as a dialog's action, its label in line with the text's edge: the offset
            // takes up the button's own 12 dp inset, and its 48 dp target sets the card's foot.
            TextButton(onClick = close, Modifier.align(Alignment.End).offset(x = 12.dp)) { Text(stringResource(R.string.chrome_tip_action)) }
        }
    }
}

/** How far the tip's caret points below the bottom of what the handle shows. */
private val HandleTipGap = 4.dp

/**
 * Where the tip's caret points, below the top of the [band] ([chromeBand]): [HandleTipGap] under
 * what the handle shows ([ChromeHandle]), its 4 dp mark or its 18 dp tag, centered in the band's
 * foot.
 */
private fun handleTipTop(band: Dp, tagged: Boolean): Dp = band - ChromeHandleHeight / 2 + (if (tagged) 9.dp else 2.dp) + HandleTipGap

/** The tip's [card] with Material's caret on top, centered, as one outline. */
@OptIn(ExperimentalMaterial3Api::class)
private class TipShape(private val card: Shape) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val caret = with(density) { TooltipDefaults.caretSize.toSize() }
        val body = Path().apply {
            addOutline(card.createOutline(Size(size.width, size.height - caret.height), layoutDirection, density))
            translate(Offset(0f, caret.height))
        }
        val point = Path().apply {
            moveTo(size.width / 2, 0f)
            lineTo((size.width + caret.width) / 2, caret.height + 1)
            lineTo((size.width - caret.width) / 2, caret.height + 1)
            close()
        }
        return Outline.Generic(Path.combine(PathOperation.Union, body, point))
    }
}

@Composable
private fun Pill(app: WebApp, icon: Bitmap?, actions: AppChromeActions, reader: Density, label: CopyLabel?, pull: AppPull) {
    val colors = MaterialTheme.colorScheme
    var menu by remember { mutableStateOf(false) }
    Surface(
        shape = CircleShape,
        color = colors.surfaceContainer,
        shadowElevation = 3.dp,
        // A shadow barely shows on a dark page; an edge does.
        border = if (isSystemInDarkTheme()) BorderStroke(1.dp, colors.outlineVariant) else null,
        modifier = Modifier
            .widthIn(max = 320.dp)
            .height(48.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = actions.home, Modifier.pullsHome(pull, actions.home)) {
                Icon(painterResource(R.drawable.ic_apps), contentDescription = stringResource(R.string.chrome_all_apps))
            }
            VerticalDivider(Modifier.height(18.dp), color = colors.outlineVariant)
            // Beside a label, the icon and chevron take only their own width, and the label the rest.
            Box(if (label == null) Modifier.weight(1f, fill = false) else Modifier) {
                val options = stringResource(R.string.options, app.name)
                Row(
                    Modifier
                        .clip(CircleShape)
                        .clickable(role = Role.Button) { menu = true }
                        .semantics { contentDescription = options }
                        .heightIn(min = 48.dp)
                        .padding(start = 10.dp, end = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppIconView(app, icon, 22.dp)
                    // Beside a label, the icon alone, as on the iPhone: the pill has no room for both.
                    if (label == null) {
                        Text(
                            app.name, style = MaterialTheme.typography.titleSmall, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false).clearAndSetSemantics {},
                        )
                    }
                    Icon(painterResource(R.drawable.ic_expand_more), contentDescription = null, tint = colors.onSurfaceVariant)
                }
                CompositionLocalProvider(LocalDensity provides reader) {
                    RoundedMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        AppMenuItems(app, actions, close = { menu = false })
                    }
                }
            }
            label?.let {
                VerticalDivider(Modifier.height(18.dp), color = colors.outlineVariant)
                CopyLabelButton(it, actions.aboutLabel, Modifier.weight(1f, fill = false))
            }
        }
    }
}

/** The app menu, in iOS's sections: the page, then this app, then the lock. All apps is the pill's own button. */
@Composable
private fun AppMenuItems(app: WebApp, actions: AppChromeActions, close: () -> Unit) {
    AppMenuItem(close, stringResource(R.string.chrome_reload), R.drawable.ic_refresh, action = actions.reload)
    HorizontalDivider()
    actions.share?.let { AppMenuItem(close, stringResource(R.string.share), R.drawable.ic_share, action = it) }
    // A guest's feedback goes to the owner; Report a problem goes to Ovenlight.
    val feedback = app.sharedBy?.let { owner -> stringResource(R.string.chrome_send_feedback_to, owner) } ?: stringResource(R.string.send_feedback)
    actions.sendFeedback?.let { AppMenuItem(close, feedback, R.drawable.ic_feedback, action = it) }
    if (actions.sendFeedback == null) {
        actions.sendFeedbackUnavailable?.let { why ->
            DropdownMenuItem(
                text = {
                    Column {
                        Text(feedback)
                        // Why, at full contrast, past the item's disabled color.
                        Text(why, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                leadingIcon = { Icon(painterResource(R.drawable.ic_feedback), contentDescription = null) },
                onClick = {},
                enabled = false,
            )
        }
    }
    actions.notifications?.let { notifications ->
        val isOn = notifications.isOn()
        DropdownMenuItem(
            text = { Text(stringResource(R.string.notifications)) },
            leadingIcon = { Icon(painterResource(R.drawable.ic_notifications), contentDescription = null) },
            trailingIcon = { Switch(checked = isOn, onCheckedChange = null) },
            onClick = {
                close()
                notifications.set(!isOn)
            },
            modifier = Modifier.semantics {
                role = Role.Switch
                toggleableState = ToggleableState(isOn)
            },
        )
    }
    AppMenuItem(close, ConnectionCopy.reportProblem, R.drawable.ic_flag, action = actions.reportProblem)
    actions.leave?.let { AppMenuItem(close, ConnectionCopy.leaveApps(it.owner), R.drawable.ic_logout, destructive = true, action = it.action) }
    HorizontalDivider()
    AppMenuItem(close, stringResource(R.string.lock_ovenlight), R.drawable.ic_lock, action = actions.lock)
}

/**
 * What tapping a copy's or a Can't reach label shows. Try again is what it offers to do, so it
 * takes the confirming place, and OK dismisses. Go live's dialog puts its own words there.
 */
@Composable
internal fun TryAgainDialog(
    title: String, detail: String, tryAgain: () -> Unit, close: () -> Unit,
    confirm: String = stringResource(R.string.try_again), dismiss: String = stringResource(R.string.ok),
) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(title) },
        text = { DialogText(detail) },
        confirmButton = { TextButton(onClick = tryAgain) { Text(confirm) } },
        dismissButton = { TextButton(onClick = close) { Text(dismiss) } },
    )
}

/** The handle's height, and the least of the band at the top of an open app, below [chromeTop] ([chromeBand]). */
val ChromeHandleHeight = 20.dp

/**
 * The height of the band at the top of an open app, below its [top]: the handle's, or more, so
 * the handle's middle sits 8 dp below where Android's swipe from the top of the screen ends. The
 * system takes a swipe that starts above that line (it pulls down the shade), so a pull from the
 * handle is the handle's. The line is the status bar's bottom, or 24 dp down, or 12 dp past a top
 * cutout, whichever is deepest: SystemGesturesPointerEventListener's swipe start, which Android 12
 * on also gives apps as the top of mandatorySystemGestures. Android 10 and 11 take nothing below
 * the status bar. A window with no status bar or cutout above it, as in the lower half of split
 * screen, isn't at the screen's top and has no such line. Pixels.
 */
fun chromeBandHeight(top: Float, statusBar: Float, cutout: Float, density: Float): Float {
    // Rounded up, as the system's sizes are whole pixels.
    val swipesEnd = if (statusBar <= 0f && cutout <= 0f) 0f else maxOf(statusBar, ceil(24 * density), if (cutout > 0f) cutout + ceil(12 * density) else 0f)
    return maxOf(ChromeHandleHeight.value * density, swipesEnd + (8 + ChromeHandleHeight.value / 2) * density - top)
}

/** The band at the top of an open app ([chromeBandHeight]), below [chromeTop]: AppHostView holds it, and the handle sits at its foot. */
val chromeBand: Dp
    @OptIn(ExperimentalLayoutApi::class)
    @Composable get() {
        val density = LocalDensity.current
        val height = chromeBandHeight(
            chromeTop.getTop(density).toFloat(),
            WindowInsets.statusBarsIgnoringVisibility.getTop(density).toFloat(),
            WindowInsets.displayCutout.getTop(density).toFloat(),
            density.density,
        )
        return with(density) { height.toDp() }
    }

/**
 * Where the band at the top of an open app and the handle in it start: below the status bar, the
 * cutout or a desktop window's caption, whichever is deepest. The same with the bars hidden for a
 * page's full screen, so the page behind it doesn't move.
 */
val chromeTop: WindowInsets
    @OptIn(ExperimentalLayoutApi::class)
    @Composable get() = WindowInsets.statusBarsIgnoringVisibility.union(WindowInsets.captionBarIgnoringVisibility)
        .union(WindowInsets.displayCutout).only(WindowInsetsSides.Top)

/**
 * What stays of the chrome while it's tucked away: a small handle at the top center, at the foot
 * of the band just below the status bar, which takes its own touches (they pull down the shade).
 * The whole band takes a tap for it, and so does a 48 dp target around the mark, reaching below
 * the band: with no status bar above, in the bottom half of split screen, the divider's grip
 * takes taps on the mark itself. Narrow, so the page's top row keeps its own taps. A pull down on
 * either goes [home] ([pullsHome]), from the mark too, which sits below the system's own swipe
 * from the top ([chromeBandHeight]). It works on any page, however the page scrolls.
 */
@Composable
private fun ChromeHandle(header: Color, tag: CopyLabel?, pull: AppPull, home: () -> Unit, reveal: () -> Unit) {
    val menu = stringResource(R.string.chrome_show_menu)
    val label = tag?.let { "${it.handleTag}. $menu" } ?: menu
    val band = chromeBand
    val above = band - ChromeHandleHeight
    Box(Modifier.fillMaxWidth()) {
        Box(Modifier.align(Alignment.TopCenter).padding(top = above).size(width = 120.dp, height = 48.dp).pointerInput(reveal) { detectTapGestures { reveal() } }.pullsHome(pull, home))
        Box(
            Modifier
                .fillMaxWidth()
                .height(band)
                .clickable(role = Role.Button, onClick = reveal)
                .pullsHome(pull, home)
                .semantics { contentDescription = label }
                .padding(top = above),
            contentAlignment = Alignment.Center,
        ) {
            // With a label, the handle is its tag.
            if (tag != null) {
                CopyTag(tag.handleTag, icon = tag.icon)
            } else {
                // At 80 percent the mark keeps 3:1 against any band (3.2 at worst, a saturated red).
                val mark = if (header.isLight()) Color.Black else Color.White
                Box(Modifier.size(width = 32.dp, height = 4.dp).background(mark.copy(alpha = 0.8f), CircleShape))
            }
        }
    }
}

/**
 * Watches the page without taking it over: its scrolling through the view's scroll listener, and
 * touches through a listener that never consumes them.
 */
@SuppressLint("ClickableViewAccessibility") // The listener only watches and returns false, so the page's own clicks run as before.
@Composable
private fun WatchPage(view: PageWebView, controller: ChromeController) {
    val density = LocalDensity.current.density
    DisposableEffect(view, controller) {
        val gestures = ChromeGestures(
            density, ViewConfiguration.get(view.context).scaledTouchSlop.toFloat(),
            onPull = { controller.reveal(fromHandle = false) },
            onScrollDown = controller::hide,
            onTap = controller::hide,
        )
        view.setOnScrollChangeListener { _, _, y, _, oldY -> gestures.scrolled(oldY, y, SystemClock.uptimeMillis()) }
        view.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) controller.putTipAway()
            gestures.touched(event.actionMasked, event.x, event.y, event.eventTime)
            false
        }
        view.onOverscrollTop = gestures::overscrolledTop
        onDispose {
            view.setOnScrollChangeListener(null)
            view.setOnTouchListener(null)
            view.onOverscrollTop = null
        }
    }
}

/** A snapshot of the view as the screen shows it, through PixelCopy, or drawn in software when that fails. */
private suspend fun snapshot(view: View): Bitmap? {
    if (view.width == 0 || view.height == 0) return null
    val window = view.context.componentActivity()?.window
    if (window != null) {
        val bitmap = createBitmap(view.width, view.height)
        val at = IntArray(2).also(view::getLocationInWindow)
        val copied = suspendCancellableCoroutine { done ->
            try {
                PixelCopy.request(
                    window, Rect(at[0], at[1], at[0] + view.width, at[1] + view.height), bitmap,
                    { result -> if (done.isActive) done.resume(result == PixelCopy.SUCCESS) }, Handler(Looper.getMainLooper()),
                )
            } catch (_: IllegalArgumentException) {
                // A window with no surface yet.
                done.resume(false)
            }
        }
        if (copied) return bitmap
        bitmap.recycle()
    }
    return runCatching { view.drawToBitmap() }.getOrNull()
}

/** The page's script result, a JSON value as text, or null when the view goes first. */
internal suspend fun WebView.evaluate(script: String): String? = suspendCancellableCoroutine { done ->
    evaluateJavascript(script) { if (done.isActive) done.resume(it) }
}

/**
 * The chrome over one open app, from the model: the pill and its menu, the page watched for the
 * pill to follow, the header color remembered as each load reads it, Send feedback, Report a
 * problem and Leave. [app] is as the registry lists it now, so a rename shows. [nodeAction]: what the
 * node's own screen over the page asks, if it is over it. [covered]: a cover, or what is left of
 * one as it fades, is under the handle.
 */
@Composable
fun AppChromeHost(
    model: AppModel, page: AppPage, app: WebApp, icon: Bitmap?, header: Color, exits: AppExits, nodeAction: NodeActionOverlay.Action?, covered: Boolean, pull: AppPull = rememberAppPull(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val loaded by page.hasLoadedOnce.collectAsState()
    val memberships by model.nodes.memberships.membershipsFlow.collectAsState()
    val trial = app.isTrial(memberships)
    val controller = remember(page, trial) { ChromeController(PreferencesStore(context), teachesHandle = !trial) }
    val feedback by page.feedback.collectAsState()
    // Whether Share applies comes from the owner's connector.
    val machines by model.sharing.machines.collectAsState()
    val shareable = remember(machines, app) { model.sharing.info(app)?.takeIf { it.second.shareable } }
    LaunchedEffect(app.id) { if (!app.isShared && app.discovered) model.sharing.refreshIfStale(model.registry.apps) }
    var noMailApp by remember { mutableStateOf<MailDraft?>(null) }
    var leaving by remember { mutableStateOf<Membership?>(null) }
    val density = LocalDensity.current.density
    val dark = isSystemInDarkTheme()
    val copyMade by page.copyMade.collectAsState()
    val looking by page.lookingForLive.collectAsState()
    val offersLive by page.offersLive.collectAsState()
    // Only what the chrome shows of the calls recomposes it.
    // The read is only the initial value: the collected flow maps the StateFlow, which emits its current value at once.
    @SuppressLint("StateFlowValueCalledInComposition")
    val calls by remember(page) { page.calls.map { it.shown }.distinctUntilChanged() }.collectAsState(page.calls.value.shown)
    val online by TailnetCore.online.collectAsState()
    // Read so the menu redraws as the computer's reply says it has Pilot Light or not.
    model.push.pilotLightHosts.collectAsState().value
    var notSaved by remember { mutableStateOf(false) }
    var aboutCopy by remember { mutableStateOf(false) }
    var aboutGoLive by remember { mutableStateOf(false) }
    var aboutCalls by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val announcer = remember(page) { CopyAnnouncer() }

    WatchPage(page.view, controller)
    // A change the copy turned down: a buzz each time, and "Not saved" for a few seconds after
    // the last of them, which TalkBack hears once for changes turned down one after another.
    LaunchedEffect(page) {
        page.refusedWrites.drop(1).collectLatest {
            haptics.performHapticFeedback(HapticFeedbackType.Reject)
            if (!notSaved) launch { announcer.say(ConnectionCopy.notSaved) }
            notSaved = true
            delay(3_000)
            notSaved = false
        }
    }
    // TalkBack hears the switch, as a reader sees the label: to the copy as it opens, and back
    // once a live page has loaded.
    val hours24 = hours24()
    LaunchedEffect(page) {
        var was = page.copyMade.value
        page.copyMade.collect { made ->
            if (made != null && was == null) launch { announcer.say(ConnectionCopy.showingCopy(made, hours24 = hours24)) }
            if (made == null) aboutCopy = false
            was = made
        }
    }
    LaunchedEffect(page) { announcer.sayLiveAgain(page.backLive, model.lock.isLocked, app.name) }
    LaunchedEffect(page) { announcer.sayCanGoLive(page.offersLive, model.lock.isLocked, app.name) }
    // The offer's dialog goes with the offer: Go live there would go live whatever holds the copy now.
    LaunchedEffect(offersLive) { if (!offersLive) aboutGoLive = false }
    // And the reader sees it: "Live again" where the copy's label was, for a few seconds.
    val liveAgain = liveAgainShown(page.backLive)
    val spellsOut by page.spellsOutCopy.collectAsState()
    // And as calls stop reaching the computer, and again after each Try again that still can't,
    // unless the Can't Reach alert over the page just said so.
    LaunchedEffect(page) {
        page.calls.map { it.failing && !it.looking }.distinctUntilChanged().drop(1).collect { cantReach ->
            if (cantReach && !page.cantReachAlert.value) launch { announcer.say(ConnectionCopy.cantReachComputer(app.sharedBy)) }
        }
    }
    LaunchedEffect(calls.failing) { if (!calls.failing) aboutCalls = false }
    CopyAnnouncements(announcer)
    // Read again in the other appearance, and on opening an app that's loaded, which may have
    // switched while it was closed: for the band alone, since only the page's first showing is
    // remembered ([AppPage.showOnceDrawn]).
    LaunchedEffect(page, dark) {
        if (!page.hasLoadedOnce.value) return@LaunchedEffect
        page.look.value = PageLook.decoded(page.view.evaluate(PageLook.script))
    }

    val membership = memberships.firstOrNull { it.id == app.membershipID }
    // The label offers to go live unless it's looking already ([CopyLabel.of]). Saying Not saved,
    // it still does: the copy's own dialog would go live with no word about what was typed.
    val goLive = offersLive && !(looking && online)
    val canReachComputer = copyMade == null && !calls.failing && nodeAction == null
    AppChrome(
        app, icon, loaded,
        AppChromeActions(
            home = exits::home,
            reload = page::reload,
            share = shareable?.let { (machine, admin) -> { model.composer.value = InviteComposer(machine, admin) } },
            sendFeedback = if (app.hasConnector && loaded && canReachComputer) {
                {
                    scope.launch {
                        // The pill and handle leave for the frame the snapshot takes.
                        controller.hiddenForSnapshot = true
                        val image = try {
                            repeat(2) { withFrameNanos {} }
                            snapshot(page.view)
                        } finally {
                            controller.hiddenForSnapshot = false
                        }
                        page.feedback.value = FeedbackDraft(image, page.view.url?.let { runCatching { URI(it) }.getOrNull() })
                    }
                }
            } else {
                null
            },
            reportProblem = { noMailApp = MailDraft.problemReport(context, model.nodes, model.pool, app).takeUnless { it.send(context) } },
            // Nor can a copy, calls that fail, or a failed node: the note could only fail. Under sign-in or
            // approval the computer isn't what's missing, so nothing says when it is back.
            sendFeedbackUnavailable = if (app.hasConnector && (copyMade != null || calls.failing || nodeAction is NodeActionOverlay.Action.Failed)) ConnectionCopy.feedbackWhenBack(app.sharedBy) else null,
            leave = membership?.let { owner -> AppChromeActions.Leave(owner.ownerName) { leaving = owner } },
            lock = model.lock::lock,
            aboutLabel = {
                when {
                    copyMade == null -> aboutCalls = true
                    goLive -> aboutGoLive = true
                    else -> aboutCopy = true
                }
            },
            notifications = if (model.push.showsSwitch(app)) {
                AppChromeActions.Notifications({ model.push.alerts(app) }) { model.setNotifications(it, app, context) }
            } else {
                null
            },
        ),
        controller,
        header,
        label = CopyLabel.shown(
            copyMade?.takeIf { loaded }?.let { made ->
                // An offline phone's Try again looks at nothing: the label stays as it was.
                CopyLabel.of(
                    made, app.sharedBy, looking = looking && online, notSaved, downApp = app.name.takeUnless { page.copyLooksForLive }, hours24 = hours24,
                    spelledOut = spellsOut, goLive = app.name.takeIf { goLive },
                )
            },
            CopyLabel.cantReach(app.sharedBy, looking = calls.looking && online).takeIf { calls.failing },
            liveAgain,
        ),
        tipWaits = covered,
        pull = pull,
    )
    val made = copyMade
    if (aboutCopy && made != null) {
        CoversPage()
        TryAgainDialog(
            ConnectionCopy.copyTitle,
            ConnectionCopy.copyDetail(
                app.name, app.sharedBy, made, hours24 = hours24, offline = !online, appDown = !page.copyLooksForLive,
                ownSlug = app.slug.takeUnless { app.isShared },
            ),
            tryAgain = {
                aboutCopy = false
                page.reload()
            },
            close = { aboutCopy = false },
        )
    }
    if (aboutGoLive && made != null) {
        CoversPage()
        TryAgainDialog(
            ConnectionCopy.goLiveTitle,
            ConnectionCopy.goLiveDetail(app.name),
            tryAgain = {
                aboutGoLive = false
                page.reload()
            },
            close = { aboutGoLive = false },
            confirm = ConnectionCopy.goLive,
            dismiss = stringResource(R.string.not_now),
        )
    }
    if (aboutCalls) {
        CoversPage()
        TryAgainDialog(
            ConnectionCopy.cantReach(app.name),
            ConnectionCopy.callsDetail(app.name, app.sharedBy, offline = !online),
            tryAgain = {
                aboutCalls = false
                page.tryCallsAgain()
            },
            close = { aboutCalls = false },
        )
    }

    feedback?.let { draft ->
        FeedbackSheet(
            app, draft, density,
            send = { FeedbackSender.send(it, app, model.nodes, model.guests) },
            onDismiss = { if (page.feedback.value === draft) page.feedback.value = null },
            scope = model.scope,
        )
    }
    noMailApp?.let { NoEmailAppDialog(it, onDismiss = { noMailApp = null }) }
    leaving?.let { membership ->
        LeaveConfirmation(membership.ownerName, onDismiss = { leaving = null }) {
            // As iOS: the app closes first, then its owner's apps go, this one among them.
            exits.leaving()
            model.scope.launch { model.guests.leave(membership.id) }
        }
    }
}
