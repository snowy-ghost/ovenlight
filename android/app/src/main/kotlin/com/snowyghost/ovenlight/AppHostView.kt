package com.snowyghost.ovenlight

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Insets
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationSource
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.tappableElement
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.doOnAttach
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Shown over an app when its connection needs someone: the owner's sign-in or device approval,
 * or a failure with a retry. Plain waiting is the app's launch placeholder. A guest never sees
 * sign-in, approval or Tailscale. The overlay itself comes with the app host.
 */
object NodeActionOverlay {
    sealed class Action {
        data object SignIn : Action()
        data object OwnerApproval : Action()
        data class Failed(val message: String) : Action()
    }

    /**
     * [overPage]: the app shows a page that loaded, live or its copy, whose Try again restarts a
     * failed node (the copy's, or a live page's under Can't reach), so a failure shows nothing
     * over it. A stuck node, which no Try again restarts, still shows its words and Back to Apps.
     * A sign-in control took before its netmap ([NodeState.landed]) shows nothing while its wait
     * runs ([signInPending]), as a node that is connecting, and Couldn't connect after, whose Try
     * again waits again. With owner mode off no wait ran, so it is the sign-in.
     */
    fun action(state: NodeState, app: WebApp, ownerEnabled: Boolean, overPage: Boolean = false, signInPending: Boolean = false): Action? {
        if (overPage && state is NodeState.Failed && !state.isStuck) return null
        if (app.isShared) {
            // A lost login means the share ended; Ovenlight removes the app.
            return if (state is NodeState.Failed) Action.Failed(state.message) else null
        }
        return when {
            state.landed && ownerEnabled -> if (signInPending) null else Action.Failed(ConnectionCopy.couldNotConnect)
            state is NodeState.NeedsLogin -> Action.SignIn
            state == NodeState.Idle && !ownerEnabled -> Action.SignIn
            state == NodeState.AwaitingApproval -> Action.OwnerApproval
            state is NodeState.Failed -> Action.Failed(state.message)
            else -> null
        }
    }

    /**
     * The node whose screen covers [app]: its own, or for one of the owner's apps [refused] before
     * the owner's tailnet is known, the owner's, which asks for the sign-in that shows whether the
     * app is on it. Once it is known, a refused app is on another account.
     */
    fun <Node : Any> coverNode(appNode: Node?, owner: Node, app: WebApp, refused: Boolean, ownerSuffix: String?): Node? =
        if (appNode == null && refused && !app.isShared && ownerSuffix.isNullOrEmpty()) owner else appNode
}

/**
 * One open app, full screen: a band at the top in the page's header color, behind the status bar
 * and the chrome's handle, and below it the web view. Until its first page loads, the overlay its
 * connection needs, Can't Reach, or its launch placeholder covers all of it, band included, as the
 * node's screen and a load error do over a page that has loaded, and each fades away over the
 * page's colors ([COVER_FADE_MILLIS]). A page that asks for
 * `viewport-fit=cover` runs to the bottom and side edges; one that doesn't sits inside the cutout,
 * and runs under the gesture handle as on iOS, or above three-button navigation on its
 * background color. Back goes back in the page while nothing covers it, then closes the app,
 * shrinking toward [origin], where its icon is (iOS's AppHostView).
 */
@Composable
fun AppHostView(model: AppModel, app: WebApp, origin: TransformOrigin = TransformOrigin.Center, onClose: () -> Unit) {
    val apps by model.registry.appsFlow.collectAsState()
    // As listed now, so a rename reaches the open app. One removed while it closes (Leave,
    // access ended) gets no new view: the pool would make its profile again, and load it.
    val listed = apps.firstOrNull { it.id == app.id } ?: return Box(Modifier.fillMaxSize().background(LocalOvenColors.current.pageBackground))
    // The same live page every time, unless the app's route changed since it was made. The
    // pool hands it the app as listed now.
    val revision by model.pool.revision.collectAsState()
    val page = remember(listed, revision) { model.pool.page(listed) }
    // Opened from the launcher, rather than back from the lock (whose root keeps what this saved)
    // or showing a replacement page: only then do the page's stopped dialogs come back on.
    val fromLauncher = rememberSaveable { mutableStateOf(true) }
    key(page) { AppPageView(model, page, listed, origin, fromLauncher, onClose) }
}

/** The [page] of [app], as the registry lists it now. */
@Composable
private fun AppPageView(model: AppModel, page: AppPage, app: WebApp, origin: TransformOrigin, fromLauncher: MutableState<Boolean>, onClose: () -> Unit) {
    val activity = LocalContext.current
    // Drawn, not just loaded: what the web view holds before its first frame never shows.
    val drawn by page.hasDrawn.collectAsState()
    val error by page.loadError.collectAsState()
    val gate by page.gate.collectAsState()
    val ownerEnabled by model.nodes.ownerEnabled.collectAsState()
    val signInStage by model.nodes.signInStage.collectAsState()
    val appNode: MembershipNode? = page.node
    val coverNode = NodeActionOverlay.coverNode(appNode, model.nodes.owner, app, refused = appNode == null, model.nodes.owner.magicDNSSuffixSeen)
    val nodeState = coverNode?.state?.collectAsState()?.value
    val lockedOut = page.node?.status?.collectAsState()?.value?.isLockedOut == true
    val iconRevisions by model.registry.iconRevisions.collectAsState()
    val icon = rememberIcon(app, iconRevisions[app.id] ?: 0) { IconDecoder.load(model.registry.iconFile(it)) }
    val cantReach by page.cantReachAlert.collectAsState()
    val neverConnected by page.neverConnected.collectAsState()
    val look by page.look.collectAsState()
    val copyMade by page.copyMade.collectAsState()
    val exits = remember(page, onClose) { AppExits(onClose, page::opened, model::appClosed) }
    val close = exits::home

    DisposableEffect(page) {
        model.pool.onScreen = app.id
        page.reopened(fromLauncher.value)
        fromLauncher.value = false
        onDispose {
            if (model.pool.onScreen == app.id) model.pool.onScreen = null
            (page.view.parent as? ViewGroup)?.removeView(page.view)
            page.detach()
        }
    }
    val tint = rememberStatusBarTint(app, covered = !drawn)
    // A later open starts in the page's own background as it last showed in this appearance, and
    // the page shows once it has painted that, or at the cap ([AppPage.remembered]).
    val opening = rememberPageBackground(app, covered = !drawn)

    val plain = LocalOvenColors.current.pageBackground
    val color = { css: String? -> css?.let(StatusBarTint::opaqueHex)?.let(::themeColor) }
    val openingColor = color(opening)
    // The band under the status bar and the handle: the page's header, or until it loads the one from its last load.
    val header = if (drawn) color(look.header) else tint
    // The owner's through the manager, which waits on a landed sign-in rather than restart ([NodeManager.restart]).
    val retryNode: () -> Unit = { coverNode?.let { node -> model.scope.launch { if (node === model.nodes.owner) model.nodes.restart() else node.restart() } } }
    // What each cover says goes with it, so one fading out keeps its words.
    val showing = Cover.of(error, drawn, copyShown = copyMade != null, gate, nodeState, app, ownerEnabled, neverConnected, signInStage != NodeManager.SignInStage.None) {
        ConnectionCopy.cantReachDetail(app, refused = appNode == null, lockedOut = lockedOut)
    }
    val pull = rememberAppPull()
    val back = rememberAppBack(canGoBack = { showing.backInPage(page.view::canGoBack) }, goBack = page.view::goBack, close = close)
    val colors = coverColors(
        showing.covers, header, color(look.background), plain,
        surface = coverSurface(showing, openingColor, plain), surfaceBand = coverBand(showing, openingColor, tint, plain),
    )
    // The bars' icons switch once each way: to the cover's from the zoom's first frame, to the
    // page's as the cover starts to leave, and back to the launcher's as the app starts to close.
    val openNow by model.router.openApp.collectAsState()
    SystemBarIcons(if (showing.covers) colors.top else colors.band, behindButtons = if (showing.covers) colors.bottom else colors.background, closing = openNow?.id != app.id)
    Box(Modifier.backShrink(back, origin).graphicsLayer { translationY = pull.offset }.fillMaxSize().background(colors.background).semantics { paneTitle = app.name }) {
        // No page runs under the status bar or the handle, which lives in this band.
        Box(Modifier.fillMaxWidth().background(colors.band).windowInsetsPadding(chromeTop).height(chromeBand))
        Box(Modifier.fillMaxSize().windowInsetsPadding(chromeTop).padding(top = chromeBand)) {
            AndroidView(
                // The activity's context before the view joins its window, where WebView registers its
                // component callbacks through it: they come off through the same context as it leaves,
                // or the application would hold every page ever shown. Focused as it joins, so a
                // keyboard reaches the page without a tap first, unless a cover is over it.
                factory = {
                    page.attach(activity)
                    val view = page.view.also { (it.parent as? ViewGroup)?.removeView(it); it.doOnAttach(View::requestFocus) }
                    NoKeyboardInsets(activity).apply { addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)) }
                },
                // Above the soft keyboard, so the field being typed into stays in view on every Android.
                // Clipped to its own bounds: a web view with no frame yet fills whatever clip it is
                // drawn in with its background, which unclipped, as the app grows from the launcher,
                // is the whole screen behind the growing app.
                modifier = Modifier.fillMaxSize().windowInsetsPadding(if (look.cover) keyboard else insideBars.union(keyboard)).clipToBounds(),
                update = { page.view.coveredBy(showing) },
            )
            FieldInViewGuard(page, covered = showing.covers) { !model.lock.isLocked.value && model.pool.onScreen == app.id }
        }
        // The page takes no touches under a cover, and TalkBack doesn't reach it either: the cover does.
        CoverLayer(showing, plain, openingColor, tint) { cover ->
            when (cover) {
                Cover.None -> Unit
                Cover.Placeholder -> LaunchPlaceholder(app, icon, coverSurface(cover, openingColor, plain))
                // A refused app has no way in that Try again could find.
                is Cover.CantReach -> CantReachView(cover, app.name, page::reload.takeIf { appNode != null }, close)
                Cover.CouldNotConnect -> LoadErrorView(
                    R.drawable.ic_wifi_off, ConnectionCopy.couldNotConnect, ConnectionCopy.couldNotConnectDetail, page::reload.takeIf { appNode != null }, close,
                )
                Cover.Offline -> LoadErrorView(R.drawable.ic_wifi_off, ConnectionCopy.offline, ConnectionCopy.offlineDetail, page::reload, close)
                is Cover.Error -> LoadErrorView(R.drawable.ic_warning, stringResource(R.string.app_cant_open, app.name), cover.message, page::reload, close)
                is Cover.Node -> {
                    // Ovenlight's own screen over the page: what the page raised goes, and it raises nothing more.
                    CoversPage()
                    DisposableEffect(Unit) {
                        page.edges.takenAway()
                        onDispose {}
                    }
                    NodeActionCard(
                        app, cover.action, deviceName = model.nodes.deviceName, busy = SignInButton.of(signInStage, phoneOffline = false).busy,
                        connect = { connectFromCover(model.nodes.owner.state.value, ownerEnabled, model.router) { model.nodes.signIn(onCover = true) } },
                        retry = retryNode,
                        close = close,
                    )
                }
            }
        }
        AppChromeHost(model, page, app, icon, colors.top, exits, nodeAction = (showing as? Cover.Node)?.action, covered = colors.cover > 0f, pull = pull)
        // Last, so full screen covers everything else and its Back comes first.
        PageEdgesLayer(page.edges, app.name)
    }
    if (cantReach) {
        CoversPage()
        AlertDialog(
            onDismissRequest = { page.cantReachAlert.value = false },
            title = { Text(ConnectionCopy.cantReach(app.name)) },
            text = { DialogText(ConnectionCopy.cantReachDetail(app, neverConnected = neverConnected, lockedOut = lockedOut)) },
            confirmButton = { TextButton(onClick = { page.cantReachAlert.value = false }) { Text(stringResource(R.string.ok)) } },
        )
    }
    CapturePrompt(page.capture, page.edges, app.name)
    DownloadSheet(model, page)
}

/** How long a cover takes to leave, and the band to change between two pages. */
internal const val COVER_FADE_MILLIS = 300

/** The one curve a cover leaves on, with everything under it: eased in and out, so its first frame barely moves. */
internal fun <T> coverFade(): FiniteAnimationSpec<T> = tween(COVER_FADE_MILLIS, easing = EaseInOut)

/**
 * What each cover is painted on: the launch placeholder on the app's own background as it last
 * showed ([opening]), when one is remembered, and Ovenlight's own screens (the node's card, Can't
 * Reach and the load errors) on [plain], the system's. A cover leaving is painted as the placeholder.
 */
internal fun coverSurface(cover: Cover, opening: Color?, plain: Color): Color =
    if (cover == Cover.Placeholder || cover == Cover.None) opening ?: plain else plain

/**
 * The band at the top of [cover]: over the page's remembered background ([opening]), the header
 * remembered with it, or [plain] where none was, as over a top that isn't one color, which is
 * what the page shows there too. Plain wherever the cover is ([coverSurface]).
 */
internal fun coverBand(cover: Cover, opening: Color?, header: Color?, plain: Color): Color =
    if (opening != null && (cover == Cover.Placeholder || cover == Cover.None)) header ?: plain else plain

/**
 * What covers an open app's page: [showing]'s own screen ([content]) on its surface
 * ([coverSurface]), over everything, band included, with its words below the band. Each arrives
 * at once on its backing, its words fading in, and leaves in one fade with its words
 * ([COVER_FADE_MILLIS]). One replaces another in the same fade, over that backing.
 */
@Composable
internal fun CoverLayer(showing: Cover, plain: Color, opening: Color? = null, header: Color? = null, content: @Composable (Cover) -> Unit) {
    // Its background keeps an empty web view from showing as one cover fades into another.
    if (showing.covers) Box(Modifier.fillMaxSize().background(coverSurface(showing, opening, plain)).pointerInput(Unit) { awaitEachGesture { awaitFirstDown().consume() } }) {
        CoverBand(coverBand(showing, opening, header, plain))
    }
    // No size transform: Cover.None measures nothing, so one would clip a cover leaving to a box
    // shrinking away, and one arriving to a box growing in. A fixed full size only centers that box.
    AnimatedContent(
        targetState = showing,
        transitionSpec = { fadeIn(coverFade()) togetherWith fadeOut(coverFade()) using null },
        label = "app cover",
    ) { cover ->
        if (cover == Cover.None) return@AnimatedContent
        // As on the launcher: nothing above gives a content color, which would leave the covers' text black.
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
            // Its words below the band, as the page's are.
            Box(Modifier.fillMaxSize().background(coverSurface(cover, opening, plain))) {
                CoverBand(coverBand(cover, opening, header, plain))
                Box(Modifier.fillMaxSize().windowInsetsPadding(chromeTop).padding(top = chromeBand)) { content(cover) }
            }
        }
    }
}

/**
 * Hands the page its window insets with no keyboard in them. The padding around it already makes
 * room for the keyboard, and on Android 11 and later WebView also cuts its visual viewport by the
 * keyboard inset it is handed (on WebView 144, Ovenlight's minimum, and later): for a frame or more
 * around each resize, the page would see a viewport shorter than its view, and Chromium's scroll to
 * the focused field would center the field in that, jumping the page or carrying the field off its
 * top. On this parent, never on the web view, whose own insets listener on Android 9 to 11 is
 * WebView's. The root's insets keep the keyboard.
 */
private class NoKeyboardInsets(context: Context) : FrameLayout(context) {
    override fun onApplyWindowInsets(insets: android.view.WindowInsets): android.view.WindowInsets =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.view.WindowInsets.Builder(insets).setInsets(android.view.WindowInsets.Type.ime(), Insets.NONE).build()
        } else {
            insets
        }
}

/** The cover's band, where the page's is, under the status bar and the handle. */
@Composable
private fun CoverBand(color: Color) = Box(Modifier.fillMaxWidth().background(color).windowInsetsPadding(chromeTop).height(chromeBand))

/**
 * The page under [showing]: under any cover, out of TalkBack's reach and taking no keys, as it
 * takes no touches. As a cover leaves, TalkBack's focus, which was on the cover, moves to the page.
 */
@SuppressLint("AccessibilityFocus") // Only the focus the leaving cover held moves, as iOS's layoutChanged does; input focus alone leaves TalkBack on nothing.
internal fun View.coveredBy(showing: Cover) {
    val wasCovered = importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    importantForAccessibility = if (showing.covers) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    takeKeys(!showing.covers)
    if (wasCovered && !showing.covers && context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true) {
        performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
    }
}

/**
 * Whether the page takes keys. One under a cover gives up its focus and its keyboard (iOS's
 * endEditing), and has its focus back once the cover goes, so a keyboard reaches it again.
 */
internal fun View.takeKeys(take: Boolean) {
    if (isFocusable == take) return
    isFocusable = take
    isFocusableInTouchMode = take
    if (take) {
        requestFocus()
        return
    }
    clearFocus()
    context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
}

internal sealed interface Cover {
    data object None : Cover
    data object Placeholder : Cover
    /** Can't reach, under its own [title] when it has one. [inviteEnded] when it's an expired starter's, which no retry can mend. */
    data class CantReach(val detail: String, val title: String? = null, val inviteEnded: Boolean = false) : Cover
    /** Can't reach, when the phone's own connection never came up, so no computer was asked. */
    data object CouldNotConnect : Cover
    data object Offline : Cover
    data class Error(val message: String) : Cover
    data class Node(val action: NodeActionOverlay.Action) : Cover

    /**
     * Whether Back goes back in the page: only while nothing covers it. Under a cover, Back closes
     * the app, as the cover's Back to Apps does, and the page stays as the cover keeps it.
     */
    fun backInPage(canGoBack: () -> Boolean): Boolean = this == None && canGoBack()

    /**
     * Whether the page is out of reach, for TalkBack too: under the node's screen, a load error,
     * or before it loads, the placeholder, You're offline, Can't reach or Couldn't connect.
     */
    val covers: Boolean get() = this != None

    companion object {
        /**
         * What covers an app's page. A load error says its own. The node's screen covers a page
         * that loaded, live or its copy, for sign-in, approval and a stuck node, which no looking
         * for the computer gets past ([NodeActionOverlay.action]). Before the page loads, it comes
         * after You're offline and shows any action. A starter past its expiry, whose copy doesn't
         * open, says what joining says of an invite that ran out, since trying again can't help
         * ([KeepWarmSession.starterExpired]).
         */
        fun of(
            error: String?, loaded: Boolean, copyShown: Boolean, gate: AppLoadGate, node: NodeState?, app: WebApp,
            ownerEnabled: Boolean, neverConnected: Boolean = false, signInPending: Boolean = false, cantReachDetail: () -> String,
        ): Cover {
            val overPage = loaded || copyShown
            val action = node?.let { NodeActionOverlay.action(it, app, ownerEnabled, overPage, signInPending) }
            return when {
                error != null -> Cover.Error(error)
                overPage && action != null -> Cover.Node(action)
                loaded -> Cover.None
                gate == AppLoadGate.Offline -> Cover.Offline
                action != null -> Cover.Node(action)
                gate == AppLoadGate.Unreachable && neverConnected -> Cover.CouldNotConnect
                gate == AppLoadGate.Unreachable -> app.sharedBy?.takeIf { KeepWarmSession.starterExpired(app) }
                    ?.let { owner -> Cover.CantReach(JoinError.Expired.message(owner, app.name), JoinError.Expired.title(owner, app.name), inviteEnded = true) }
                    ?: Cover.CantReach(cantReachDetail())
                else -> Cover.Placeholder
            }
        }
    }
}

/**
 * The colors of an open app as a cover comes and goes. A cover is Ovenlight's own surface, in the
 * app's plain background: it covers the band and the bottom too, arrives at once ([cover] is 1
 * from that frame on, while it is up) and leaves in one fade with its words.
 */
internal data class CoverColors(
    val cover: Float,
    /** The band under the status bar and the handle: the page's header. */
    val band: Color,
    /** The page's own background, which the cover leaves on. */
    val background: Color,
    /** What the status bar's icons and the handle's mark sit on: the band, under what is left of the cover. */
    val top: Color,
    /** What three-button navigation's sit on: the page's background, under what is left of the cover. */
    val bottom: Color,
)

/**
 * The [CoverColors] for a page whose header and background read as [header] and [background],
 * each [plain] when the page gives none. A cover arrives at once, as its plain backing does, and
 * leaves in its fade. Under a cover the band takes a new header at once, so the cover leaves over
 * the colors the page shows; between two shown pages it fades. The cover is in [surface], its
 * band in [surfaceBand] ([coverBand]).
 */
@Composable
internal fun coverColors(covered: Boolean, header: Color?, background: Color?, plain: Color, surface: Color = plain, surfaceBand: Color = surface): CoverColors {
    val leaving by animateFloatAsState(if (covered) 1f else 0f, if (covered) snap() else coverFade(), label = "cover")
    // As the band's snap below, the arrival's lands a frame later: a cover is 1 in this very frame.
    val cover = if (covered) 1f else leaving
    val target = header ?: plain
    val fading by animateColorAsState(target, if (cover > 0f) snap() else coverFade(), label = "band")
    // The snap lands a frame later: under a cover the band is the header in this very frame.
    val band = if (cover > 0f) target else fading
    val page = background ?: plain
    return CoverColors(cover, band, page, top = lerp(band, surfaceBand, cover), bottom = lerp(page, surface, cover))
}

/**
 * The status bar's icons over [band], and the navigation bar's over [behindButtons]: the colors
 * behind them. [closing]: the launcher's, as the app shrinks back into it.
 */
@Composable
private fun SystemBarIcons(band: Color, behindButtons: Color, closing: Boolean) {
    val view = LocalView.current
    val dark = isSystemInDarkTheme()
    // enableEdgeToEdge sets the icons again on a configuration change, so they're set after it.
    val configuration = LocalConfiguration.current
    val light = if (closing) !dark else band.isLight()
    val buttonsLight = if (closing) !dark else behindButtons.isLight()
    DisposableEffect(light, buttonsLight, dark, configuration) {
        val bars = view.context.componentActivity()?.window?.let { WindowCompat.getInsetsController(it, view) }
        bars?.isAppearanceLightStatusBars = light
        bars?.isAppearanceLightNavigationBars = buttonsLight
        onDispose {
            bars?.isAppearanceLightStatusBars = !dark
            bars?.isAppearanceLightNavigationBars = !dark
        }
    }
}

/**
 * The soft keyboard, which a page stops above. Its inset includes the navigation bar under it. The
 * page makes room for a rising keyboard once, at the end of its rise, not frame by frame: Chromium
 * brings the focused field into view at the first resize after the keyboard shows, and a resize
 * early in the rise would spend it while a low field is still in view. Otherwise the page keeps room
 * for the keyboard where it is: as it goes down, and through a back swipe, which on Android 16 marks
 * the keyboard hidden as it starts while the keyboard only dips with the finger and comes back up if
 * the swipe is let go. So it never grows under a keyboard still on screen.
 */
@OptIn(ExperimentalLayoutApi::class)
private val keyboard: WindowInsets
    @Composable get() = OnceKeyboard(WindowInsets.imeAnimationSource, WindowInsets.imeAnimationTarget, WindowInsets.ime).only(WindowInsetsSides.Bottom)

/** [keyboardRoom] on each side of Compose's keyboard insets. */
private class OnceKeyboard(private val source: WindowInsets, private val target: WindowInsets, private val ime: WindowInsets) : WindowInsets {
    override fun getLeft(density: Density, layoutDirection: LayoutDirection) =
        keyboardRoom(source.getLeft(density, layoutDirection), target.getLeft(density, layoutDirection), ime.getLeft(density, layoutDirection))
    override fun getTop(density: Density) = keyboardRoom(source.getTop(density), target.getTop(density), ime.getTop(density))
    override fun getRight(density: Density, layoutDirection: LayoutDirection) =
        keyboardRoom(source.getRight(density, layoutDirection), target.getRight(density, layoutDirection), ime.getRight(density, layoutDirection))
    override fun getBottom(density: Density) = keyboardRoom(source.getBottom(density), target.getBottom(density), ime.getBottom(density))
}

/**
 * The room a page keeps for the keyboard, from where its move started ([source]) and ends
 * ([target]) and where it is ([ime]). Where the move ends, once the keyboard is there
 * ([keyboardLanded]). Until then, the smaller of where the move started and the larger of where it
 * ends and where the keyboard is: for a show, where it started, until it arrives, and as the
 * keyboard goes down or dips, the keyboard where it is.
 *
 * A dispatch that reports the keyboard hidden partway through a show, as a page that drops its
 * focus and takes it again can cause, leaves the start and end at 0 while the keyboard keeps
 * rising, and the page stays where it was until a show ends. Room at rest needs the keyboard where
 * its move ends, or past it, as every move seen here leaves it: a keyboard anywhere else gets at
 * most where its move started.
 */
internal fun keyboardRoom(source: Int, target: Int, ime: Int) = if (keyboardLanded(source, target, ime)) target else minOf(source, maxOf(target, ime))

/**
 * Whether the keyboard has come to where its move from [source] ends ([target]): there, or past it
 * the way it moved. Android 10's compat animation brings the keyboard up on an interpolator that
 * passes its end by 0.24%, so a frame can read it a pixel past where its move ends, two from
 * 1,057 px, after one that read it there.
 */
internal fun keyboardLanded(source: Int, target: Int, ime: Int) = if (target >= source) ime >= target else ime <= target

/**
 * Brings the page's focused field into view once the keyboard has come up and the page has made
 * room for it, if Chromium left it out of view. Chromium scrolls the field into view only for a
 * keyboard the WebView's own show brings up, at the view's next shrink: a keyboard another show
 * brought up first leaves the field under it.
 *
 * It starts as the page gets keyboard padding it didn't have, whoever brought the keyboard up, and
 * as a page is composed again under a keyboard already up. Then it waits for the page to be focused
 * in a focused window, unlocked, on screen and under no cover, with the padding landed and the view
 * at its size ([FIELD_BACK]), for up to [FIELD_BACK_BOUND_MILLIS]. The padding can land first on a
 * step short of the keyboard, as on the navigation bar alone on the API 36 emulator, so the script
 * can start before the keyboard's full height arrives, or arrive after it to a page shorter than it
 * was told, and no later change of height may end it. A dialog the page itself raised (an alert,
 * confirm or prompt, or its ask to open a site or another app) holds the window's focus, so that
 * wait's clock stops while it is up on screen: on Android 10 the keyboard can stay up for a field
 * the page focuses as its prompt closes. A height change with the keyboard staying up never starts
 * it, and a touch after the start stops it: the person may have scrolled away from the field. It
 * reads only where things are on the page, keeps nothing and moves the page at most once.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FieldInViewGuard(page: AppPage, covered: Boolean, onScreen: () -> Boolean) {
    val root = LocalView.current
    val density = LocalDensity.current
    val padding = keyboard
    val source = WindowInsets.imeAnimationSource
    val target = WindowInsets.imeAnimationTarget
    val ime = WindowInsets.ime
    val scope = rememberCoroutineScope()
    val wanted = rememberUpdatedState { !covered && onScreen() && page.view.isFocused && page.view.hasWindowFocus() }
    DisposableEffect(page, density) {
        val view = page.view
        fun padded() = padding.getBottom(density) > 0
        // The padding has landed on the keyboard's height, and the view has taken its size.
        fun landed(): Boolean {
            val bottom = target.getBottom(density)
            if (bottom == 0 || padding.getBottom(density) != bottom || !keyboardLanded(source.getBottom(density), bottom, ime.getBottom(density))) return false
            val at = IntArray(2).also(view::getLocationInWindow)
            return view.rootView.height - at[1] - view.height == bottom
        }
        var wasPadded = false
        var guard: Job? = null
        fun look() {
            val now = padded()
            if (now && !wasPadded) {
                guard?.cancel()
                guard = scope.launch {
                    val from = SystemClock.elapsedRealtime()
                    var waited = 0L
                    var last = from
                    while (!(wanted.value() && landed())) {
                        val now = SystemClock.elapsedRealtime()
                        if (page.edges.dialog.value !is PageEdges.Dialog.FromPage || !page.edges.visible) waited += now - last
                        last = now
                        if (!padded() || waited > FIELD_BACK_BOUND_MILLIS) return@launch
                        delay(16)
                    }
                    if (view.lastTouch?.let { it < from } != false) view.evaluateJavascript("($FIELD_BACK)(${view.height / view.resources.displayMetrics.density})", null)
                }
            }
            wasPadded = now
        }
        val layout = ViewTreeObserver.OnGlobalLayoutListener { look() }
        look()
        root.viewTreeObserver.addOnGlobalLayoutListener(layout)
        onDispose {
            root.viewTreeObserver.removeOnGlobalLayoutListener(layout)
            guard?.cancel()
        }
    }
}

/**
 * How long after the page's resize the guard leaves the field to Chromium: just above the largest
 * wait seen from the resize to Chromium's first scroll, 564 ms on the API 36 emulator with
 * animations on. Short is the safe side: a guard that goes first puts the field where Blink would,
 * and Chromium's own scroll then finds it in view, at the cost of an instant move for a smooth one.
 */
internal const val FIELD_BACK_AFTER_MILLIS = 600

/**
 * How long the guard waits from the page's resize for the page to settle: [FIELD_BACK_AFTER_MILLIS]
 * and as long again, for a Chromium scroll that starts near its end to run and three still frames
 * to follow. The same bounds the wait for the resize from the script's start, and the host's wait
 * from the padding's start for the page to be ready and the view at its size.
 */
internal const val FIELD_BACK_BOUND_MILLIS = 1_200

/**
 * The guard's page side, called with the view's height in CSS pixels. It waits for the frame whose
 * visual viewport, by its scale, is at or below that height, giving up after
 * [FIELD_BACK_BOUND_MILLIS]: a page laid out wider than the screen is zoomed out and has a taller
 * innerHeight. Then at least [FIELD_BACK_AFTER_MILLIS], and until three frames pass with scrollY and
 * the visual viewport still, within [FIELD_BACK_BOUND_MILLIS] of the resize. Stillness alone would
 * pass in the gap before Chromium's scroll starts, and Chromium's scroll runs on over anything the
 * guard does. A touch or a wheel in that time stops it, as a touch-down stops Chromium's. A touch
 * inside a frame after the script starts isn't seen, nor a wheel before it starts, and a cover that
 * comes up after it starts doesn't stop it: the one move it may make then is under the cover. Nor
 * does a change of the page's height ([FieldInViewGuard] says why), so a keyboard put away with no
 * touch inside that time still gets the move, which on a page that scrolled itself away from its
 * focused field as it got shorter brings the field back.
 *
 * Then it moves the focused field ([FOCUSED_ELEMENT]) as Chromium does for a tap, only if its caret
 * is out of the visual viewport, or the field fits there and isn't wholly in: a field that fits to
 * the middle, a taller one to the top, or as far as shows its caret. The caret is the selection's
 * in an editable element and the field itself otherwise, which counts as shown when any of it is,
 * so a field taller than the view may keep its caret out of view until a key is typed, when Blink
 * shows it. It moves no more and no less than a tap would: a field with no area or wholly above or
 * left of the page is left as it is, and so is one fixed in place by itself or what holds it with
 * no scroller between that can still move toward it (one that scrolls, has more to show, and isn't
 * at its end on the field's side), and a page that lets the keyboard cover it. A hidden field at
 * the caret, as code editors keep, comes into view as a tap brings it.
 */
internal val FIELD_BACK = """
    (height) => {
        const start = performance.now();
        let resized = null, last = null, still = 0, touched = false;
        const touch = () => touched = true, kinds = ['pointerdown', 'touchstart', 'wheel'];
        kinds.forEach(k => addEventListener(k, touch, { capture: true, passive: true }));
        const bring = () => {
            $FOCUSED_ELEMENT
            if (!e || e === e.ownerDocument.body || e === e.ownerDocument.documentElement) return;
            const meta = document.querySelector('meta[name=viewport]')?.content ?? '';
            if (navigator.virtualKeyboard?.overlaysContent || /interactive-widget\s*=\s*overlays-content/.test(meta)) return;
            const lift = r => {
                let x = 0, y = 0;
                for (let w = e.ownerDocument.defaultView; w !== window; w = w.parent) {
                    const f = w.frameElement, b = f.getBoundingClientRect();
                    x += b.left + f.clientLeft; y += b.top + f.clientTop;
                }
                return { left: r.left + x, right: r.right + x, top: r.top + y, bottom: r.bottom + y, width: r.width, height: r.height };
            };
            const selection = e.isContentEditable ? e.ownerDocument.getSelection() : null;
            const caret = () => {
                const r = selection?.rangeCount ? selection.getRangeAt(0).getBoundingClientRect() : null;
                return r?.height ? lift(r) : null;
            };
            const box = lift(e.getBoundingClientRect());
            if (box.width <= 0 || box.height <= 0) return;
            if (box.right + scrollX <= 0 || box.bottom + scrollY <= 0) return;
            const v = visualViewport, vLeft = v.offsetLeft, vTop = v.offsetTop, vRight = vLeft + v.width, vBottom = vTop + v.height;
            const inside = r => r.left >= vLeft - 1 && r.right <= vRight + 1 && r.top >= vTop - 1 && r.bottom <= vBottom + 1;
            const meets = r => r.right > vLeft && r.left < vRight && r.bottom > vTop && r.top < vBottom;
            const fits = box.width <= v.width && box.height <= v.height, at = caret();
            if ((at ? inside(at) : meets(box)) && (!fits || inside(box))) return;
            // Whether a scroller can still move toward the field: down to one below the visual viewport, else up.
            const down = box.bottom > vBottom;
            const moves = n => {
                const y = n.ownerDocument.defaultView.getComputedStyle(n).overflowY;
                const scrolls = n === n.ownerDocument.scrollingElement ? y !== 'hidden' && y !== 'clip' : y === 'auto' || y === 'scroll';
                return scrolls && n.scrollHeight > n.clientHeight && (down ? n.scrollTop + n.clientHeight < n.scrollHeight - 1 : n.scrollTop > 0);
            };
            for (let n = e, free = false; n && !free; n = n.parentElement ?? n.getRootNode().host ?? n.ownerDocument.defaultView.frameElement) {
                free = n !== e && moves(n);
                if (!free && n.ownerDocument.defaultView.getComputedStyle(n).position === 'fixed') return;
            }
            e.scrollIntoView({ block: fits ? 'center' : 'start', inline: 'nearest', behavior: 'instant' });
            const under = fits ? 0 : (caret()?.bottom ?? -Infinity) + 10 - (v.offsetTop + v.height);
            if (under > 0) scrollBy({ top: under, behavior: 'instant' });
        };
        // Whether to look again next frame.
        const waits = now => {
            if (touched) return false;
            if (resized === null) {
                if (visualViewport.height * visualViewport.scale - height >= 1) return now - start < $FIELD_BACK_BOUND_MILLIS;
                resized = now;
            }
            if (now - resized > $FIELD_BACK_BOUND_MILLIS) return false;
            const v = visualViewport, seen = [scrollY, v.offsetLeft, v.offsetTop, v.height].join(' ');
            still = seen === last ? still + 1 : 0;
            last = seen;
            if (now - resized < $FIELD_BACK_AFTER_MILLIS || still < 3) return true;
            bring();
            return false;
        };
        const frame = now => waits(now) ? requestAnimationFrame(frame) : kinds.forEach(k => removeEventListener(k, touch, true));
        requestAnimationFrame(frame);
    }
""".trimIndent()

/**
 * Where a page that doesn't cover the screen sits below the band: inside the cutout and side bars,
 * and above navigation buttons. Only three-button navigation has a tappable bottom; the gesture
 * handle has none.
 */
private val insideBars: WindowInsets
    @Composable get() = WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal)
        .union(WindowInsets.tappableElement.only(WindowInsetsSides.Bottom))

/**
 * What an app shows below the band until its first page loads: its icon in the middle, and a
 * spinner with "Connecting…" only after a beat, so fast loads never show one.
 */
@Composable
internal fun LaunchPlaceholder(app: WebApp, icon: Bitmap?, background: Color = LocalOvenColors.current.pageBackground) {
    var spinner by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(700)
        spinner = true
    }
    val label = ConnectionCopy.connecting(to = app.name)
    Column(
        Modifier.fillMaxSize().background(background).clearAndSetSemantics { contentDescription = label },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        AppIconView(app, icon, 96.dp)
        val alpha by animateFloatAsState(if (spinner) 1f else 0f, tween(250), label = "spinner")
        Column(Modifier.padding(top = 24.dp).alpha(alpha), horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.5.dp)
            Text(
                ConnectionCopy.connecting, Modifier.padding(top = 8.dp),
                style = MaterialTheme.typography.bodyMedium, color = wordsOn(background),
            )
        }
    }
}

/**
 * The placeholder's words: the theme's muted ones on its own background, and on an app's
 * remembered one, which can be any tone, [primaryOn] it.
 */
@Composable
internal fun wordsOn(background: Color): Color =
    if (background == LocalOvenColors.current.pageBackground) MaterialTheme.colorScheme.onSurfaceVariant else primaryOn(background)

/** Black on a light [background], white on a dark one: at least 4.5:1 on any, mid-tones too, where muted words fade into it. */
internal fun primaryOn(background: Color): Color = if (background.isLight()) Color.Black else Color.White

/**
 * Can't reach, with Try again unless its invite ran out, which Back to apps alone answers, as
 * joining does.
 */
@Composable
internal fun CantReachView(cover: Cover.CantReach, app: String, retry: (() -> Unit)?, close: () -> Unit) = LoadErrorView(
    R.drawable.ic_computer, cover.title ?: ConnectionCopy.cantReach(app), cover.detail, retry.takeUnless { cover.inviteEnded }, close,
    backIsPrimary = cover.inviteEnded,
)

/**
 * Can't Reach, or a page that couldn't load, on the page's background as the placeholder before
 * it: Try again, and the way back to the apps, as the one filled button when [backIsPrimary], as
 * joining's Done is for an invite that ran out. Its title is the join screen's display title.
 */
@Composable
internal fun LoadErrorView(icon: Int, title: String, message: String, retry: (() -> Unit)?, close: () -> Unit, backIsPrimary: Boolean = false) {
    // A pane, so TalkBack says it as it replaces the placeholder.
    CenteredScroll(Modifier.background(LocalOvenColors.current.pageBackground).semantics { paneTitle = title }, contentPadding = 24.dp) {
        Icon(painterResource(icon), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(40.dp))
        Text(title, Modifier.padding(top = 16.dp).semantics { heading() }, style = OvenType.displayTitle, textAlign = TextAlign.Center)
        Text(withCommand(message, ConnectionCopy.doctor), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        val primary: @Composable (Int, () -> Unit) -> Unit = { label, action ->
            Button(onClick = action, Modifier.padding(top = 24.dp).widthIn(max = 440.dp).fillMaxWidth().heightIn(min = 56.dp)) {
                Text(stringResource(label), style = MaterialTheme.typography.titleMedium)
            }
        }
        retry?.let { primary(R.string.try_again, it) }
        if (backIsPrimary) {
            primary(R.string.app_back_to_apps, close)
        } else {
            TextButton(onClick = close, Modifier.padding(top = if (retry == null) 24.dp else 8.dp)) { Text(stringResource(R.string.app_back_to_apps)) }
        }
    }
}

/**
 * The app's Connect cover: the page the owner's node asks for, over the app, or with owner mode
 * off, Connect my computer's one tap, whose sign-in opens over the app too ([Router.offerSignInPage]).
 */
internal fun connectFromCover(state: NodeState, ownerEnabled: Boolean, router: Router, signIn: () -> Unit) {
    when (state) {
        // With no URL, the sign-in control took waits for its netmap ([NodeManager.signIn]), with no page and no restart.
        is NodeState.NeedsLogin -> state.url?.let { router.presentTab(RootSheet.Login(it)) } ?: signIn()
        NodeState.AwaitingApproval -> router.presentTab(RootSheet.Approve)
        else -> if (!ownerEnabled) signIn()
    }
}

/**
 * The owner's sign-in or device approval, or a failure, in the launcher's card for the same step,
 * with the way back to the apps. A guest sees only a failure.
 */
@Composable
internal fun NodeActionCard(app: WebApp, action: NodeActionOverlay.Action, deviceName: String, connect: () -> Unit, retry: () -> Unit, close: () -> Unit, busy: Boolean = false) {
    // A pane, so TalkBack says it as it comes up, over the app's copy among others.
    val title = when (action) {
        NodeActionOverlay.Action.SignIn -> ConnectionCopy.signIn(toOpen = app.name)
        NodeActionOverlay.Action.OwnerApproval -> stringResource(R.string.approve_this_phone)
        // The stuck card is titled as the launcher's, its fix the body.
        is NodeActionOverlay.Action.Failed -> if (NodeState.Failed(action.message).isStuck) ConnectionCopy.stuckTitle else action.message
    }
    CenteredScroll(Modifier.background(LocalOvenColors.current.pageBackground).semantics { paneTitle = title }) {
        val card = Modifier.padding(24.dp).widthIn(max = 480.dp)
        // On the page's white the launcher's white card would show only its shadow: a step off white.
        val container = if (isSystemInDarkTheme()) cardColor else MaterialTheme.colorScheme.surfaceContainerLow
        val back: @Composable ColumnScope.() -> Unit = {
            TextButton(onClick = close, Modifier.align(Alignment.CenterHorizontally)) { Text(stringResource(R.string.app_back_to_apps)) }
        }
        when (action) {
            NodeActionOverlay.Action.SignIn ->
                LauncherCard(
                    R.drawable.ic_lan, ConnectionCopy.signIn(toOpen = app.name), null, if (busy) LauncherWelcome.starting else stringResource(R.string.app_sign_in),
                    card, container, back, connect, busy = busy,
                )
            NodeActionOverlay.Action.OwnerApproval -> LauncherCard(
                R.drawable.ic_verified_user, stringResource(R.string.approve_this_phone), approveBody(deviceName), stringResource(R.string.launcher_open_machines),
                card, container, back, connect, spoken = approveSpoken(deviceName),
            )
            is NodeActionOverlay.Action.Failed -> {
                val stuck = NodeState.Failed(action.message).isStuck
                // Couldn't connect says what the load error does.
                val body = when {
                    stuck -> ConnectionCopy.stuckBody
                    action.message == ConnectionCopy.couldNotConnect -> ConnectionCopy.couldNotConnectDetail
                    else -> null
                }
                LauncherCard(
                    R.drawable.ic_warning, title, body?.let { AnnotatedString(it) },
                    stringResource(R.string.try_again).takeUnless { stuck }, card, container, back, retry,
                )
            }
        }
    }
}
