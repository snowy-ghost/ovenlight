package com.snowyghost.ovenlight

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.webkit.WebViewCompat
import com.snowyghost.ovenlight.core.Core
import java.time.Instant
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * How long past its load a page may take to be ready ([PageLook.readyToShow]) before it shows as
 * it is, counted by the page's own clock in its own process ([PageLook.script]), so a busy one is
 * still drawn before it shows: a timer in the app would run out while the page's process is too
 * busy to answer, and show a page it has not drawn.
 */
internal const val REVEAL_CAP_MILLIS = 500L

/**
 * How long [awaitDrawn] waits in all before the page shows as it is: only for a page's process
 * that never answers, or a frame's callback WebView keeps while the view is off screen.
 */
internal const val REVEAL_BACKSTOP_MILLIS = 2_000L

/**
 * How long after a page shows, or loads again, its look is watched, read about every frame
 * ([LOOK_WATCH_MILLIS]) so the band follows a page that turns dark by script as it shows, while
 * the fade has barely begun, and the last reading remembered.
 */
internal const val LOOK_SETTLES_MILLIS = 1_000L
private const val LOOK_WATCH_MILLIS = 16L

/**
 * Returns once a page that has just loaded is [ready] (asked again until it is), and then a frame
 * holding it is drawn: [frame] has returned, which WebView does once a frame holding the DOM as it
 * was is ready to draw (postVisualStateCallback). Past [REVEAL_BACKSTOP_MILLIS] it returns anyway.
 * Loading alone says nothing of paint: a page can finish before its first frame, or build its
 * screen by script after, on a document that is still blank and white.
 */
internal suspend fun awaitDrawn(ready: suspend () -> Boolean, frame: suspend () -> Unit) {
    withTimeoutOrNull(REVEAL_BACKSTOP_MILLIS) {
        while (!ready()) delay(READY_POLL_MILLIS)
        frame()
    }
}

private const val READY_POLL_MILLIS = 50L

/**
 * One app's web view and everything about loading it (iOS's WebCoordinator): its profile, its
 * route through [node], the gate that waits for the node and probes the app's host before the
 * first navigation, and what the page's client sees. Main thread only.
 */
@SuppressLint("RequiresFeature") // WebViewSetup is Ready only once it found every feature used here.
class AppPage(
    app: WebApp,
    /** The node the app loads through; null when its route is refused, and nothing loads. */
    val node: MembershipNode?,
    private val pool: WebViewPool,
    private val nodes: NodeManager,
    private val scope: CoroutineScope,
    context: Context,
    /** The copy the page this one replaces showed: this one opens it at once as it was, when it has one. */
    private val copyBefore: ShownCopy? = null,
) {
    /**
     * What a copy on screen knew, for the page that replaces its own (see [WebViewPool.replace]):
     * [seen], whether its page had loaded, so it could have shown.
     */
    data class ShownCopy(val looksForLive: Boolean, val returnTo: String?, val seen: Boolean, val tap: PinnedTap? = null)

    /** A tapped notification's page (its address without the fragment) and the app node it may load from alone (see [open]). */
    data class PinnedTap(val page: String, val node: String)

    /** The app as the pool last handed this page out, so a rename since then reaches the copy's own words (see [WebViewPool.page]). */
    var app = app
        internal set

    private val profileName = WebProfiles.profileName(app.dataStoreID)
    /** Its route's name in the core, which says what became of the page's calls by it (see [called]). */
    internal val routeKey = ProxyChallenge.routeKey(profileName)

    /** Null for an app Keep Warm can't serve. */
    private val keepWarm: KeepWarmSession? = KeepWarmSession.create(app, node, scope)

    /** Off screen it holds the application's context; on screen, the activity's (see [attach]). */
    val context = MutableContextWrapper(context.applicationContext)
    /**
     * As tall as where it shows: without layout params WebView takes its height as wrap-content,
     * and a page's `100vh` comes out as 0.
     */
    val view = PageWebView(this.context).apply { layoutParams = ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT) }

    /** Links out, other apps, the page's dialogs, file input and full screen; made once the profile is on. */
    val edges: PageEdges

    private val mutableGate = MutableStateFlow(AppLoadGate.Waiting)
    val gate: StateFlow<AppLoadGate> = mutableGate
    private val loaded = MutableStateFlow(false)
    val hasLoadedOnce: StateFlow<Boolean> = loaded
    private val drawn = MutableStateFlow(false)
    /** The page has loaded and drawn ([awaitDrawn]): what lifts the covers. */
    val hasDrawn: StateFlow<Boolean> = drawn
    private var drawing: Job? = null
    /** Where the look the page first showed in is remembered, which the next open starts in. */
    private val tint = StatusBarTint(PreferencesStore(context))
    private val error = MutableStateFlow<String?>(null)
    val loadError: StateFlow<String?> = error

    /** The gate gave up because the node never came up, not because the app didn't answer: the phone's own connection. */
    private val mutableNeverConnected = MutableStateFlow(false)
    val neverConnected: StateFlow<Boolean> = mutableNeverConnected

    /** What [loadError] came from, in codes only, for Report a Problem (see [AppLoadGate.loadFailure]). */
    var loadFailure: String? = null
        get() = field.takeIf { error.value != null }
        private set

    /**
     * Whether the page lays itself out under the bars, and its colors, read as each page finishes
     * loading and before the first one shows, so it never moves (and again by the chrome).
     */
    val look = MutableStateFlow(PageLook())

    /**
     * The background the app's page last showed in this appearance, as `#rrggbb`, which a later
     * open starts in and waits for the page to paint before it shows ([showOnceDrawn]), read as
     * each reading asks, so a page loaded out of its window has it too. The web view's own color
     * stays its white whatever is remembered: WebView draws it wherever a page whose scheme is
     * light paints nothing, so it is part of how the page looks.
     */
    val remembered: String? get() = tint.background(app, isNight())

    /**
     * Send feedback while it's open. It outlasts the lock, which takes the screen apart, and goes
     * once it's sent or closed, when the app closes, or with the page.
     */
    val feedback = MutableStateFlow<FeedbackDraft?>(null)

    /** Reload, over a page already loaded, couldn't reach the computer: say so, once. */
    val cantReachAlert = MutableStateFlow(false)

    /** While the page shows the app's Keep Warm copy: when the copy was made. */
    private val mutableCopyMade = MutableStateFlow<Instant?>(null)
    val copyMade: StateFlow<Instant?> = mutableCopyMade

    /**
     * A copy's page just showed: for [CopyLabel.SPELLED_OUT_MILLIS] the handle spells out when the
     * copy was saved ([CopyLabel.spelledOut]), then shortens to its tag, as Live again does.
     */
    private val mutableSpellsOutCopy = MutableStateFlow(false)
    val spellsOutCopy: StateFlow<Boolean> = mutableSpellsOutCopy
    private var spellOut: Job? = null

    /** The app's own page shows, live, with nothing wrong over it: a moment of success for the rating prompt. */
    val opened: Boolean
        get() = opened(loaded.value, mutableCopyMade.value, error.value, cantReachAlert.value, mutableCalls.value.failing)

    /** While Try again or Reload looks for the computer under a copy (see [lookAgain]). */
    private val mutableLookingForLive = MutableStateFlow(false)
    val lookingForLive: StateFlow<Boolean> = mutableLookingForLive

    /**
     * While the copy on screen stays though its computer answers, for the person's own text in
     * it, touched or not, so its label can offer to go live ([retryQuietly]). A probe that can't
     * go live ends it, and so does the copy going. It is set only while the page is on screen
     * and unlocked, since what TalkBack says of it names the app.
     */
    private val mutableOffersLive = MutableStateFlow(false)
    val offersLive: StateFlow<Boolean> = mutableOffersLive

    /** Changes the copy on screen has turned down, so its label can say so. */
    private val mutableRefusedWrites = MutableStateFlow(0)
    val refusedWrites: StateFlow<Int> = mutableRefusedWrites

    /**
     * Times the app came back live: a live page that loaded after a copy whose page showed, or
     * calls that reach the computer again after it couldn't be reached, so TalkBack can say the
     * app is live again.
     */
    private val mutableBackLive = MutableStateFlow(0)
    val backLive: StateFlow<Int> = mutableBackLive

    /** Whether the live page's own calls reach its computer (see [called]). */
    private val mutableCalls = MutableStateFlow(CallWatch())
    val calls: StateFlow<CallWatch> = mutableCalls

    /**
     * Whether the copy showing looks for the computer by itself (see [showCopy]). It doesn't
     * when the computer answers and the app on it is what's down.
     */
    var copyLooksForLive = true
        private set

    /** Answers the page's requests ahead of the copy, for device tests' pages that arrive late. Debug builds only: a release leaves it out. */
    @Volatile
    internal var testAnswers: ((WebResourceRequest) -> WebResourceResponse?)? = null

    /** Holds a load's look reading until the device test lets it go, for a reading that lands late. */
    internal var testHoldsAtLoad: ((release: () -> Unit) -> Unit)? = null

    /** Downloads are under way (set by [downloads]); the pool keeps such pages. */
    var isDownloading = false

    /** Its renderer went while it was downloading off screen; it goes once they finish, and shows no copy meanwhile (see [showCopy]). */
    var rendererGone = false
        private set

    /** The copy it showed as its renderer went, for the page that replaces it (see [rendererGone]). */
    var copyWhenGone: ShownCopy? = null
        private set

    /** Its downloads, refetched on its route with its profile's cookies (PageDownloads.kt). */
    val downloads = PageDownloads(
        app.id, app.startURL, DownloadShelf.folder(context), scope,
        mayStart = { edges.mayDownload },
        // Over a copy, the copy answers, as it does the page: the route is cleared.
        client = {
            val proxied = TailnetCore.client(routeKey).apply { keepWarm?.server?.let { addInterceptor(it.downloads) } }
            PageDownloads.client(proxied, ProfileCookieJar(WebViewCompat.getProfile(view).cookieManager))
        },
        freeBytes = { DownloadShelf.freeBytes(this.context.applicationContext) },
        busy = { busy ->
            isDownloading = busy
            pool.downloading.busy(this, busy)
            if (!busy && rendererGone) pool.replace(this, copyWhenGone)
        },
        failed = DownloadNotice(this.context.applicationContext)::say,
    )

    /** Its microphone and camera (PageCapture.kt). */
    val capture = PageCapture(
        app, ownersHosts = { nodes.ownersHosts }, isLocked = { pool.isLocked.value }, isOnScreen = { shown }, mayRaise = { edges.mayRaise }, covered = OvenlightCovers::up, scope = scope,
        permissions = { needed, refusedForGood, done ->
            CaptureMonitor.watch(this.context) { OvenlightApp.model.lifecycle.started }
            RuntimePermissions.request(this.context, needed, refusedForGood, done)
        },
        holds = { RuntimePermissions.holds(this.context, it) },
        stillCapturing = { camera -> CaptureMonitor.capturing(this.context, camera) },
        destroy = { pool.replace(this) },
    )

    /** First navigations that failed at the connection level after the probe answered. */
    private var failedLoads = 0

    /** First pages the connector answered for because the app itself was down. */
    private var appDownLoads = 0

    /**
     * This try's app-down page was counted. The same page can report it twice: WebView may send
     * its HTTP error before onPageStarted, and the page's script reads it again as it finishes.
     */
    private var appDownCounted = false

    /** The navigation under way failed, so its finished page doesn't count as loaded. */
    private var navigationFailed = false

    /**
     * When the page last asked for a page of its own in the main frame, as `location.replace` or a
     * link does, while nothing has committed, failed or finished since.
     */
    private var navigatingSince: Long? = null

    /**
     * A navigation of the page's own is under way ([navigatingSince]), for at most the time its
     * computer has to answer ([AppLoadGate.reachTimeout]). While it is, the page doesn't show
     * ([showOnceDrawn]): what is on screen is on its way out. Past that, it is the page there
     * again, whatever became of a navigation that never said how it ended.
     */
    private val navigating: Boolean
        get() = navigatingSince?.let { SystemClock.elapsedRealtime() - it < AppLoadGate.reachTimeout.inWholeMilliseconds } == true

    /** An app-down page or a lost load's error page was shown, so history is cleared once the real page loads. */
    private var clearHistoryOnLoad = false

    private val navigations = PageNavigations()
    private var gateJob: Job? = null
    private var destroyed = false
    private var shown = false

    /** Checks a live page coming back on screen (see [checkStillLive]). */
    private var liveCheck: Job? = null

    /** Whether the page is checking that its computer is still there; tests ask. */
    internal val checksStillLive: Boolean get() = liveCheck?.isActive == true

    /** Ends Try again's "Looking for" over a copy (see [lookAgain]). */
    private var looking: Job? = null

    /** Looks for the computer after a call missed it (see [watchCalls]). */
    private var callLook: Job? = null

    /**
     * Where the live app picks up after a copy (see [leaveCopy]), which [loadStart] keeps
     * loading until a live page has, and the page the copy opened on.
     */
    private var returnTo: String? = null

    /**
     * Whether the live page [returnTo] loads says Live again: only after a copy whose label could
     * have shown, its page loaded as it left (see [leaveCopy]).
     */
    private var liveAgainDue = false

    /**
     * Whether the first live page says Live again for the copy the page before showed (see
     * [runGate]), whatever [returnTo] is.
     */
    private var liveAgainCarried = false

    /**
     * The page the next live load opens: one a tapped notification names (see [open]), or where
     * a page lost to a failed load picks up (see [failed]).
     */
    private var firstPage: String? = null

    /**
     * The page a tapped notification opens, which loads only from the app node its message was
     * posted for, and never from the cache, until a live load of it has finished (see [load]).
     */
    private var pinnedTap: PinnedTap? = null

    /** The address of the latest live page a GET loaded, where a page lost to a failed load goes back to (see [failed]). */
    private var livePage: String? = null

    /** The latest main-frame request's address and method, which [Client.shouldInterceptRequest] sees off the main thread. */
    @Volatile
    private var mainFrameRequest: Pair<String, String>? = null

    /** Loads lost over a page on screen, each soon after the page came back from the one before (see [failed]). */
    private var lostLoads = 0

    /** When the live page came back from its latest lost load, by the clock that runs while the phone sleeps. */
    private var cameBack: Long? = null
    private var copyLanding: String? = null

    /** The copy opening, which every call to show it meanwhile waits for (see [showCopy]). */
    private var copyOpening: Deferred<Boolean>? = null

    /** This opening's missing or old copy is counted already (see [CopyMisses]). */
    private var missCounted = false

    /** The copy is giving way to the live app (see [leaveCopy]), which nothing else may start meanwhile. */
    private var leavingCopy = false

    /**
     * The empty page that takes the page's place as the copy opens or leaves, its address, and
     * whether its load has started (see [clearPage]). Only that address counts: a page answered
     * before may commit late. The page's interceptor reads the first two.
     */
    @Volatile
    private var clearing: CompletableDeferred<Boolean>? = null
    @Volatile
    private var clearingPage: String? = null
    private var clearingStarted = false

    /**
     * The copy's opening gave up on its empty page, which may still finish (see [clearPage]): a
     * late empty page is one whose finish comes after the wait gave up. Any other page that
     * commits, and Ovenlight's own next load, take its place.
     */
    private var clearingLate = false

    /**
     * Counts the times the page on screen stopped counting as loaded, so an answer about an
     * earlier page can't mark this one loaded (see onPageFinished).
     */
    private var unloads = 0

    /**
     * Counts each document that commits, and each unload, so a wait for a page to show, or a
     * reading of its look, made for one document counts for nothing once another is on screen
     * ([showOnceDrawn]), as with a page that replaces itself by script as it loads.
     */
    private var documents = 0

    /**
     * Where the live page moves once it has loaded, when the page to load differs from the one
     * on screen only by its fragment (see [loadAnew]).
     */
    private var fragmentAfterLoad: String? = null

    /** The page script's channel (PageBridge.kt), offered to each new document. */
    private val bridge: PageBridge

    init {
        // The profile goes on before anything else touches the view.
        WebViewCompat.setProfile(view, profileName)
        WebViewSetup.configure(view)
        if (node != null) {
            // Not while a view of the same store, just dropped, may still send from its copy. A
            // copy opening meanwhile clears the route again before its first page loads, and if
            // it fails to open, the view still has its route.
            Core.clearRoute(routeKey)
            KeepWarmSession.routeLive(app.dataStoreID) {
                if (!destroyed && keepWarm?.isOpen != true) Core.setRoute(routeKey, node.id)
            }
        } else {
            Core.clearRoute(routeKey)
        }
        edges = PageEdges(
            app, view, this.context, scope, pool.isLocked, OvenlightApp.model.lifecycle, capture, isShown = { shown }, covered = OvenlightCovers::up,
            home = ::goHome,
            stopDownloads = {
                downloads.cancel()
                DownloadShelf.drop(app.id)
            },
            controlHosts = { nodes.controlHosts },
            inStarter = { copyMade.value != null && pool.guests.isClaiming(app) },
            stop = pool.rendererEnds.of(app.id),
        )
        view.webViewClient = Client()
        view.webChromeClient = edges.chrome
        // A navigation that turns out to be a download ends there, with no page.
        view.setDownloadListener { url, agent, disposition, type, length ->
            navigatingSince = null
            downloads.onDownloadStart(url, agent, disposition, type, length)
        }
        bridge = PageBridge(view, app.startURL, capture, downloads, scope)
        view.onPause()
    }

    // The view on screen

    /** The view joins the activity's window: dialogs and pickers need the activity. */
    fun attach(activity: Context) {
        context.baseContext = activity
    }

    /** The view left the screen, and holds the application again so it doesn't keep the activity. */
    fun detach() {
        context.baseContext = context.applicationContext
    }

    internal fun onScreen() {
        missCounted = false
        shown = true
        view.onResume()
        appeared()
    }

    internal fun offScreen() {
        shown = false
        mutableOffersLive.value = false
        endLiveCheck()
        edges.takenAway()
        view.onPause()
        capture.stop()
    }

    /**
     * The page came on screen, from the launcher or the lock, or, with [cameToFront], back from
     * another app: one that shows its copy looks for its computer, and a live one brings a new
     * copy when it's due, and checks that its computer is still there. A copy that doesn't look
     * by itself looks only as the app opens and at Try Again, as the error screen it stands in
     * for did: back from another app, one whose pages won't load with the app up would only
     * fail again. A download that leaving Ovenlight ended says so now. A copy past its age goes
     * ([dropIfAged]), and so does a starter past its expiry, but on the page on screen as
     * Ovenlight comes back to the front, which keeps it until it leaves the screen.
     */
    internal fun appeared(cameToFront: Boolean = false) {
        downloads.returned()
        if (dropIfAged(starters = !cameToFront)) return
        if (copyMade.value != null) {
            if (copyLooksForLive || !cameToFront) watchForLive()
        } else if (loaded.value) {
            keepWarm?.refreshIfDue()
            // A check that starts looks for the computer itself, and leaves the calls' look to its
            // end: one started now would say Can't reach over a copy the check could still take.
            if (!checkStillLive() && mutableCalls.value.missedSince != null) watchCalls()
        }
    }

    /**
     * Drops the page when the copy it shows is past its age (see [KeepWarmSession.goesForAge]),
     * on screen or kept off it: the pool's new page finds no copy, and shows what an app without
     * one shows, at the page a notification asked for meanwhile. With [starters], so does a
     * starter past its expiry, whose copy the new page doesn't open (see
     * [KeepWarmSession.starterExpired]).
     */
    internal fun dropIfAged(starters: Boolean = true): Boolean {
        if (copyMade.value == null) return false
        if (keepWarm?.goesForAge() != true && !(starters && KeepWarmSession.starterExpired(app))) return false
        pool.replace(this)
        pinnedTap?.let { tap -> pool.page(app).open(firstPage ?: tap.page, tap.node) }
        return true
    }

    // Loading

    /** Every app waits for its host to answer before the first navigation (see AppLoadGate). */
    fun start() = openGate()

    /**
     * Try Again, and Reload. A page that already loaded stays on screen while the path is checked
     * again, and so does a copy (see [lookAgain]). A ready node its app's computer hasn't answered
     * since it started starts again ([MembershipNode.restartIfUnheard]): under a copy at once, since
     * its looks were already missing, and otherwise if the gate's first look through it misses. Not
     * at a reopen ([reopened]), which would restart it at every open while the computer sleeps.
     */
    fun reload() {
        pool.rendererEnds.startOver(app.id)
        restart(tapped = true)
    }

    /**
     * Loads the page again: Try Again and Reload, a reopen of a page that didn't load, and an
     * empty page that came late. Only the first two start the renderer count and the person's
     * stop over.
     */
    private fun restart(tapped: Boolean = false) {
        failedLoads = 0
        appDownLoads = 0
        lostLoads = 0
        cameBack = null
        error.value = null
        mutableNeverConnected.value = false
        endCalls()
        if (tapped && (copyMade.value != null || copyOpening != null)) node?.restartIfUnheard(app.host)
        if (copyMade.value != null) return lookAgain()
        // A copy opening shows in a moment, and whoever opened it looks for the computer: a new
        // gate meanwhile wouldn't know the copy is there.
        if (copyOpening != null) return
        mutableGate.value = mutableGate.value.next(AppLoadGate.Event.Retry)
        openGate(restartingOnMiss = tapped)
    }

    /**
     * The app's screen took this page. Reopening an app that couldn't reach its computer, or
     * couldn't load, tries again. One stopped because its renderer keeps ending stays stopped:
     * only Try Again starts that over. Opened [fromLauncher], its stopped dialogs come back on
     * (see [RendererEnds]).
     */
    fun reopened(fromLauncher: Boolean) {
        if (fromLauncher) edges.allowDialogsAgain()
        val stopped = pool.rendererEnds.exhausted(app.id)
        if (retriesOnReopen(loaded.value, mutableGate.value == AppLoadGate.Unreachable, error.value, stopped)) restart()
    }

    /** The renderer keeps ending (see [RendererEnds]): the error, with Try Again to start over. */
    fun failRenderer() {
        OvenlightLog.w("${app.host}: the page's renderer keeps ending")
        loadFailure = "page failed (renderer gone)"
        error.value = ConnectionCopy.pageFailed
    }

    /** Opens the gate. With [restartingOnMiss], a first probe that misses restarts a node its app's computer hasn't answered since it started (see [reload]). */
    private fun openGate(restartingOnMiss: Boolean = false) {
        gateJob?.cancel()
        gateJob = scope.launch { runGate(restartingOnMiss) }
    }

    private fun advance(event: AppLoadGate.Event) {
        mutableGate.value = mutableGate.value.next(event)
        if (!mutableGate.value.headsForLive) failShare()
    }

    // A share

    /** A share waiting for the gate, or on its way until the computer answers. */
    internal var pendingShare: ShareRequest? = null
        private set

    /**
     * It's on its way, and goes once: a load after this (Reload, Try Again) is the page's own,
     * since the app may already have the share and a second POST could add it twice.
     */
    private var shareStarted = false

    /** The address the share went to, which a reload must not send again. */
    private var sharedAddress: String? = null

    /**
     * Where in history the share's page, a redirect's included, landed (see [loadStart]): a later
     * page at its address is an entry of its own, which Reload loads again. WebView's entries
     * have no identity, so one that took its place after Back, at its address, counts as the
     * share's: Reload loads the start page there, and never sends the share again.
     */
    private var sharedIndex: Int? = null

    /** The share's page has started, and [sharedIndex] waits for it to finish. */
    private var shareLanding = false

    /** A page has started since the share's load did, so what finishes now is no page it replaced. */
    private var shareCommitted = false

    /** A failed share is on its way to taking the place of the page on screen (see [backFromFailedShare]). */
    private var shareFailingOverPage = false

    /**
     * Whether a share can start here. A view on a copy gives way to a new one, so the share's own
     * gate decides, and one whose renderer went can't load again.
     */
    val canTakeShare: Boolean
        get() = mutableGate.value.headsForLive && copyMade.value == null && copyOpening == null && clearing == null && !rendererGone && !destroyed

    /**
     * Opens the share's request in the live app, or tells the person why it didn't get there.
     * Every way a copy could open, or a failed load be tried again, drops it first ([failShare]).
     * A page that can't take one ([canTakeShare]) drops it, whoever hands it over, as on iPhone,
     * so a view on a copy never holds a share for its gate's next load.
     */
    fun share(request: ShareRequest) {
        pendingShare = request
        shareStarted = false
        shareCommitted = false
        if (!canTakeShare || pool.rendererEnds.exhausted(app.id)) return failShare()
        if (mutableGate.value != AppLoadGate.Ready) return
        if (!routeIsCurrent() || !nodeMayCarry) return failShare()
        // A first page found the app down and waits to try again, which would load over the share.
        if (appDownCounted) {
            gateJob?.cancel()
            appDownLoads = 0
        }
        loadStart()
    }

    /**
     * The share goes no further, and the page carries on as it would have: the live app, its
     * copy, or Can't Reach. Before it went, nothing was sent. Once it went, the app may have it:
     * even the connector's word that the app is down can come after the app stored the share.
     */
    private fun failShare() {
        if (pendingShare == null) return
        pendingShare = null
        OvenlightLog.i("${app.host}: a share wasn't sent")
        pool.shareFailure.value = ShareCopy.notSent(app, shareStarted, phoneOffline = !TailnetCore.online.value)
    }

    /** The share's own load failed, or the connector said the app is down. */
    private fun shareLoadFailed() {
        if (shareStarted && pendingShare != null) {
            // With no page before it, the next page takes its place, so Back can't send it.
            if (loaded.value) shareFailingOverPage = true else clearHistoryOnLoad = true
        }
        failShare()
    }

    /**
     * WebView commits a failed load, its error page or the connector's answer, where iOS keeps
     * the page: the page on screen comes back, or the start page with nothing to go back to.
     */
    private fun backFromFailedShare(): Boolean {
        if (!shareFailingOverPage) return false
        shareFailingOverPage = false
        val history = view.copyBackForwardList()
        if (history.currentItem?.url?.let(::withoutFragment) != sharedAddress) return false
        if (history.currentIndex > 0) view.goBack() else loadStart()
        return true
    }

    /** Waits for the node, then probes this app's host until it answers or time runs out. */
    private suspend fun runGate(restartingOnMiss: Boolean) {
        // Nothing loads from a new app node while the old one's data is kept.
        pool.afterNodeChange(app)
        // A refused route has no way in; a shared app's always has its owner's node.
        if (node == null) {
            if (app.isShared) pool.guests.collectOrphans()
            return giveUp()
        }
        // The page before this one showed its copy, and this one goes on from there.
        if (copyBefore != null) {
            returnTo = copyBefore.returnTo
            pinnedTap = copyBefore.tap
            if (showCopy(lookingForLive = copyBefore.looksForLive)) {
                // A page on screen came on before its copy opened, when appeared() had nothing to
                // do, so it runs now. Off screen, only a copy that looks by itself looks, as in
                // giveUpForCopy.
                if (shown) appeared() else if (copyBefore.looksForLive) retryQuietly()
                return
            }
            // The copy showed in the page before, if its page had loaded, when this one's copy doesn't open.
            liveAgainCarried = copyBefore.seen
        }
        // An invite still being claimed opens as its starter copy at once: until the claim lands,
        // its computer answers only that this phone isn't invited.
        if (pool.guests.isClaiming(app) && showCopy()) return retryQuietly()
        val opened = TimeSource.Monotonic.markNow()
        val deadline = NodeDeadline()
        var probingSince: TimeMark? = null
        var copyTried = false
        var restartOnMiss = restartingOnMiss
        while (mutableGate.value == AppLoadGate.Waiting || mutableGate.value == AppLoadGate.Probing) {
            // Not even a probe goes through a node the app's route no longer names.
            if (!routeIsCurrent()) return
            // No network: the copy, or say so at once, and start over quietly when one comes. A
            // page that already loaded stays and is checked as usual, as on iPhone.
            val online = TailnetCore.online.value
            if (!online && !loaded.value) {
                // Its copy at once, when it has one, which goes live once the computer answers.
                if (showCopy()) return retryQuietly()
                advance(AppLoadGate.Event.PhoneOffline)
                TailnetCore.online.first { it }
                if (mutableGate.value != AppLoadGate.Offline) return
                advance(AppLoadGate.Event.PhoneOnline)
                deadline.restart()
                probingSince = null
                continue
            }
            val state = node.state.value
            if (state == NodeState.Ready && nodeMayCarry) {
                advance(AppLoadGate.Event.NodeReady)
                deadline.restart()
                // Its computer is listed offline, asleep most likely: its copy or Can't Reach
                // shows at once, and the app opens as soon as the computer answers.
                if (!loaded.value && node.isListedOffline(app.host)) {
                    giveUp()
                    return retryQuietly()
                }
                // Its computer missed a look or a check lately: its copy shows at once, and goes live
                // as soon as the computer answers. Asked before the gate's own first probe, whose miss
                // would count. Not with a share on its way, which the copy would drop.
                if (!loaded.value && probingSince == null && pendingShare == null && keepWarm?.hasCopy == true && node.missedLately(app.host) && showCopy()) {
                    OvenlightLog.i("${app.host}: unreachable")
                    return retryQuietly()
                }
                val since = probingSince ?: TimeSource.Monotonic.markNow().also { probingSince = it }
                when (node.canReach(app)) {
                    Reach.Reached -> {
                        advance(AppLoadGate.Event.Reached)
                        return loadStart(reload = true)
                    }
                    // The owner stopped sharing it; Ovenlight takes the app away. One still being
                    // claimed stays, and waits for the claim.
                    Reach.NotInvited -> {
                        pool.guests.accessEnded(listOf(app))
                        if (!pool.guests.isClaiming(app)) return
                        giveUp()
                        return retryQuietly()
                    }
                    // The node starts again, and the gate waits for it as for any node.
                    Reach.Unreachable -> if (restartOnMiss && node.restartIfUnheard(app.host)) {
                        restartOnMiss = false
                        probingSince = null
                        continue
                    }
                }
                restartOnMiss = false
                if (since.elapsedNow() >= AppLoadGate.reachTimeout) return giveUpForCopy()
                // One missed probe and a copy on hand: the copy shows, and goes live as soon as the
                // computer answers. A copy that fails to open leaves the probes to their limit. Not
                // with a share on its way, which the copy would drop, nor after a load that reached
                // the computer and failed, which probes on. A reload over a live page gives way the
                // same, as on iPhone.
                if (!copyTried && pendingShare == null && failedLoads == 0 && keepWarm?.hasCopy == true) {
                    copyTried = true
                    if (showCopy()) {
                        OvenlightLog.i("${app.host}: unreachable")
                        return retryQuietly()
                    }
                }
                delay(1_000)
            } else {
                advance(AppLoadGate.Event.NodeNotReady)
                probingSince = null
                // Sign-in and node failures have their own screens and wait for the owner. A node
                // still connecting shows the app's copy after a moment, and one that failed (not
                // stuck, which may yet end) at once.
                val connectingOrFailed = state is NodeState.Failed || state.isBusy
                // A node retrying is up, and its computer listed offline won't answer the retries:
                // its copy or Can't Reach at once, as with a ready node, and the app opens as soon
                // as the computer answers. An open carrying a share keeps the waits below, which
                // the share would lose with the copy.
                if (state is NodeState.Retrying && !loaded.value && pendingShare == null && node.isListedOffline(app.host)) {
                    giveUp()
                    return retryQuietly()
                }
                val sinceOpened = opened.elapsedNow()
                val failed = state is NodeState.Failed && !state.isStuck
                // A failed node's copy waits the moment too while it would drop a share. Unlogged,
                // as it repeats at every change of the node's state.
                if (connectingOrFailed && (failed && pendingShare == null || sinceOpened >= KeepWarm.nodeWait) && showCopy()) return retryQuietly()
                val left = deadline.left(state)
                if (!left.isPositive()) return giveUpForCopy(neverConnected = AppLoadGate.neverConnected(state))
                // Until the node, its tailnet or the phone's network changes, a busy node's time
                // runs out, or the moment its copy may show. Only a value other than the one read
                // above ends the wait, so the loop can't spin.
                val untilCopy = if (connectingOrFailed && keepWarm != null && sinceOpened < KeepWarm.nodeWait) KeepWarm.nodeWait - sinceOpened else Duration.INFINITE
                val seen = Triple(state, node.status.value, online)
                withTimeoutOrNull(minOf(left, untilCopy)) {
                    combine(node.state, node.status, TailnetCore.online, ::Triple).first { it != seen }
                }
            }
        }
    }

    /**
     * Probes the app behind its Can't Reach screen or its copy until it answers, Try Again starts
     * over, [until] passes, or the app closes to the launcher, after which opening it again tries
     * again. A copy goes live within seconds of the computer answering, and one that doesn't look
     * by itself once the app on it answers too. Its offer to go live ends with the look, except
     * one that ran out its time on screen: the copy and the text that holds it stay, so the offer
     * does too, until the page leaves the screen ([offScreen]) or a look starts again.
     */
    private suspend fun retryQuietly(until: TimeMark? = null) {
        var offerStays = false
        try {
            lookForLive(until)
            offerStays = until?.hasPassedNow() == true && shown && copyMade.value != null
        } finally {
            if (!offerStays) mutableOffersLive.value = false
        }
    }

    private suspend fun lookForLive(until: TimeMark?) {
        val node = node ?: return
        while ((mutableGate.value == AppLoadGate.Unreachable || mutableGate.value == AppLoadGate.Copy) && routeIsCurrent()) {
            var offers = false
            if (node.state.value == NodeState.Ready && nodeMayCarry) {
                var reach = node.canReach(app)
                // The connector answers that probe itself, so a copy shown because the app on the
                // computer is down stays while it's still down.
                if (reach == Reach.Reached && copyMade.value != null && !copyLooksForLive && !node.appAnswers(app)) reach = Reach.Unreachable
                // Nor while the person is using it, since going live clears what they typed: the
                // first probe after they stop goes live. Their touch holds it ([hold]), and so does
                // text they edited in the page, while a field in it still holds text, whether or
                // not it has focus. Text only the page put there doesn't, so a page that fills and
                // focuses its own fields still goes live. While their text holds it, the label
                // offers to go live, until a probe can't go live. Try again, Reload and Go
                // live go live at once. Lost: text in a closed shadow root, and text an editor
                // keeps outside the page's fields. A copy whose page hasn't loaded goes live at
                // once: no one has typed into it.
                if (reach == Reach.Reached && copyMade.value != null && loaded.value && !mutableLookingForLive.value) {
                    val use = readUse(view)
                    val hold = hold(view.lastTouch?.let { it > SystemClock.elapsedRealtime() - TOUCH_WINDOW_MILLIS } == true, use, bridge.edited)
                    if (hold != null) reach = Reach.Unreachable
                    offers = hold?.text == true
                }
                when (reach) {
                    Reach.Reached -> {
                        if (mutableGate.value != AppLoadGate.Unreachable && mutableGate.value != AppLoadGate.Copy) return
                        if (copyMade.value == null) {
                            advance(AppLoadGate.Event.Woke)
                            return loadStart(reload = true)
                        }
                        OvenlightLog.i("${app.host}: its computer is back")
                        // Once the copy's page is gone, the live app loads, whatever started
                        // meanwhile. Until then the copy stays, and the next probe tries again.
                        // Nothing that comes meanwhile cuts the handover short.
                        val live = withContext(NonCancellable) {
                            leaveCopy().also { live ->
                                if (!live) return@also
                                advance(AppLoadGate.Event.Woke)
                                loadStart(reload = true)
                            }
                        }
                        if (live) return
                    }
                    Reach.NotInvited -> {
                        pool.guests.accessEnded(listOf(app))
                        if (!pool.guests.isClaiming(app)) return
                    }
                    Reach.Unreachable -> Unit
                }
            }
            // The lock may have come while the probe was out.
            mutableOffersLive.value = offers && shown
            // A copy the mailbox brought meanwhile stands in for Can't Reach.
            if (mutableGate.value == AppLoadGate.Unreachable && copyMade.value == null && keepWarm?.hasCopy == true && showCopy()) continue
            if (until?.hasPassedNow() == true) return
            delay(AppLoadGate.quietRetryInterval)
            if (!shown) return
        }
    }

    /**
     * Can't Reach, or the copy when there is one, even over a page already on screen, which
     * could only fail to change anything.
     */
    private suspend fun giveUp(neverConnected: Boolean = false) {
        // Its failure says so itself.
        val sharing = pendingShare != null
        // A copy another call opened meanwhile, such as the live check's, stays, and that call
        // looks for the computer.
        if (copyMade.value != null) return
        OvenlightLog.i("${app.host}: unreachable")
        if (showCopy()) return
        // The mailbox may have a copy its computer left there.
        if (keepWarm != null) pool.mailbox?.fetchIfDue(app)
        mutableNeverConnected.value = neverConnected
        advance(AppLoadGate.Event.GaveUp)
        // A page already on screen keeps it; the person's Reload checks the path again.
        if (loaded.value) {
            mutableGate.value = AppLoadGate.Ready
            cantReachAlert.value = !sharing
        }
    }

    /** Gives up, and while the copy stands in, keeps looking for the computer. */
    private suspend fun giveUpForCopy(neverConnected: Boolean = false) {
        giveUp(neverConnected)
        if (mutableGate.value == AppLoadGate.Copy && copyLooksForLive) retryQuietly()
    }

    /**
     * Loads the start page, or with [reload] the page the view has, unless the route changed or
     * its node may not carry it. After a copy it loads where the live app picks up instead (see
     * [leaveCopy]): a load, never a reload, which would send again whatever the page on screen
     * was asked with.
     */
    internal fun loadStart(reload: Boolean = false) {
        appDownCounted = false
        if (!routeIsCurrent() || !nodeMayCarry || destroyed) return failShare()
        error.value = null
        fragmentAfterLoad = null
        clearingLate = false
        if (shareStarted) pendingShare = null
        pendingShare?.let { request ->
            shareStarted = true
            sharedAddress = withoutFragment(request.url)
            sharedIndex = null
            shareCommitted = false
            lostLoads = 0
            cameBack = null
            if (request.body != null) view.postUrl(request.url, request.body) else view.loadUrl(request.url, request.headers)
            return
        }
        val current = view.url?.takeIf { it != "about:blank" }
        val history = view.copyBackForwardList()
        // The share's by its address, or the one it was asked at, which a redirect leaves behind,
        // and once it landed, by its place in history.
        val asked = history.currentItem?.originalUrl?.let(::withoutFragment)
        val onShare = sharedAddress != null && (current?.let(::withoutFragment) == sharedAddress || asked == sharedAddress) &&
            sharedIndex.let { it == null || it == history.currentIndex }
        val page = returnTo
        when {
            page != null -> scope.launch { loadAnew(page) }
            // Never the share again: the start page instead. A page to open comes first, since
            // the page on screen can be a failed load's (see [failed]).
            reload && firstPage == null && current != null && !onShare -> view.reload()
            else -> load(firstPage ?: app.startURL.toString())
        }
    }

    /**
     * Loads [url], the tapped page from its app node alone ([pinnedTap]): `Ovenlight-Node` names
     * the node, whose connector refuses a request for another (409 `other_node`), and the cache is
     * skipped, where a page from another node could wait.
     */
    private fun load(url: String) {
        val tap = pinnedTap?.takeIf { it.page == withoutFragment(url) } ?: return view.loadUrl(url)
        view.settings.cacheMode = WebSettings.LOAD_NO_CACHE
        view.loadUrl(url, mapOf(NODE_HEADER to tap.node))
    }

    /** The tapped page loaded, or went: loads go as ever. */
    private fun endTap() {
        if (pinnedTap == null) return
        pinnedTap = null
        view.settings.cacheMode = WebSettings.LOAD_DEFAULT
    }

    /**
     * Opens a page of the app, as a notification's tap asks, from the app node [node] alone: at once
     * over a live page, or as the first load when none has loaded. Over a copy, the copy shows the
     * page when it holds it, and the live app picks up there, unless the person moves on from there.
     */
    fun open(url: String, node: String) {
        view.pageChanges += 1
        firstPage = url
        pinnedTap = PinnedTap(withoutFragment(url), node)
        if (!loaded.value) return
        if (copyMade.value == null) return loadStart()
        val keepWarm = keepWarm ?: return
        // Moving on is measured from the tap, not from where the copy first opened.
        if (keepWarm.holds(url)) {
            copyLanding = null
            scope.launch { loadAnew(url) }
        } else {
            copyLanding = view.url
        }
    }

    /** Home, from a page elsewhere: the start page, the copy's when the copy shows. */
    private fun goHome() {
        if (copyMade.value != null) return view.loadUrl(app.startURL.toString())
        returnTo = null
        loadStart()
    }

    /**
     * Loads [url] as a new document. One that differs from the page on screen only by its
     * fragment would only move within that page: the document loads, then its fragment. The
     * page's own fragment goes first, since WebView adds a history entry for a load that drops
     * one, and a load of the address on screen replaces it instead.
     */
    private suspend fun loadAnew(url: String, keepFragment: Boolean = true) {
        clearingLate = false
        val document = withoutFragment(url)
        val current = view.url
        if (current == null || withoutFragment(current) != document) return load(url)
        if (current != document) dropFragment()
        if (destroyed) return
        if (keepFragment && url != document) fragmentAfterLoad = url
        load(document)
    }

    /** Takes the fragment off the address on screen, without a navigation. */
    private suspend fun dropFragment() {
        withTimeoutOrNull(2.seconds) {
            suspendCancellableCoroutine { done ->
                view.evaluateJavascript("history.replaceState(history.state, '', location.pathname + location.search)") { done.resume(Unit) }
            }
        }
    }

    /**
     * Checked before every probe and load: the node the app's route names now is the one this
     * view's profile was routed through (see [Routing.mayLoad]). If not, the pool drops this
     * page and the app's screen makes a new one through the right node. Cached pages render with
     * no route at all, so a stale view must never load.
     */
    private fun routeIsCurrent(): Boolean {
        if (Routing.mayLoad(node, nodes.node(app))) return true
        OvenlightLog.i("${app.host}: route changed, making a new view")
        pool.replace(this)
        return false
    }

    /** The owner's node carries only names on the owner's known tailnet; guest nodes carry their own apps. */
    private val nodeMayCarry: Boolean
        get() = node !== nodes.owner || Routing.isOnOwnersTailnet(app.startURL.host.orEmpty(), nodes.owner.magicDNSSuffixSeen)

    /** The first page's app is down on its computer: the placeholder stays while it's tried again, then the error says so. */
    private fun appIsDown() {
        if (appDownCounted) return
        appDownCounted = true
        clearHistoryOnLoad = true
        if (appDownLoads >= AppLoadGate.appDownRetries.size) {
            appDownLoads = 0
            // The copy, when there is one, which doesn't look for the computer by itself: the
            // computer answers, and its app is what's down.
            scope.launch {
                if (showCopy(lookingForLive = false)) return@launch
                loadFailure = AppLoadGate.appDownFailure
                error.value = ConnectionCopy.notResponding(app)
            }
            return
        }
        val wait = AppLoadGate.appDownRetries[appDownLoads]
        appDownLoads += 1
        OvenlightLog.i("${app.host}: the app is down, trying again in $wait")
        gateJob?.cancel()
        gateJob = scope.launch {
            delay(wait)
            // Where the load was going: the page a copy gave way to keeps its place.
            loadStart()
        }
    }

    private fun failed(code: Int, description: String, url: String?, method: String?) {
        shareLoadFailed()
        if (loaded.value) {
            // A share goes back to the page it failed over (see [backFromFailedShare]), and
            // another site's page is no page of the app's.
            val appsOwn = url?.let(NavigationPolicy::pageURI)?.let { NavigationPolicy.isAppOrigin(it, app.startURL) } == true
            if (shareFailingOverPage || !appsOwn) return
            // WebView puts its error page where the page was, where iOS keeps the page, so the
            // page is gone whoever started the load, and goes on as one that didn't load.
            unload()
            if (copyMade.value == null) {
                // The live app picks up where a load that couldn't reach the computer was going,
                // else on the page it left: never a form's POST or the share again.
                val next = if (method == "GET" && code in retryableThroughNode) url else livePage
                firstPage = next?.takeIf { withoutFragment(it) != sharedAddress } ?: app.startURL.toString()
                // History keeps the error page, and maybe a POST's answer that only fails again:
                // the page that comes back starts it over, so Back leaves the app, as from a page
                // opened fresh.
                clearHistoryOnLoad = true
                if (code in retryableThroughNode) {
                    gateJob?.cancel()
                    // A page that loses its load again soon after it's back, as a form it sends
                    // as it opens does, would come and go for good: past two, the copy that
                    // doesn't look by itself, or Can't Reach, until the person tries again.
                    lostLoads = if (cameBack?.let { SystemClock.elapsedRealtime() - it < lossesTogether.inWholeMilliseconds } == true) lostLoads + 1 else 1
                    cameBack = null
                    if (lostLoads > MAX_FAILED_LOADS) {
                        gateJob = scope.launch {
                            if (showCopy(lookingForLive = false)) return@launch
                            loadFailure = AppLoadGate.loadFailure(code, description)
                            error.value = cantReachDetail(app, node)
                        }
                        return
                    }
                    // The node carried the load, so its computer is what didn't answer: the copy
                    // there when the copy holds that page, or Can't Reach, at once. The gate
                    // leaves Ready first, as for a first page that failed, or it can't give up.
                    advance(AppLoadGate.Event.LoadFailed)
                    gateJob = scope.launch {
                        giveUp()
                        retryQuietly()
                    }
                    return
                }
            }
        }
        // A copy that can't load has nothing to show: Can't Reach, whose Try again looks for the
        // computer, then the copy, again.
        if (copyMade.value != null) {
            scope.launch {
                if (!withContext(NonCancellable) { leaveCopy() }) return@launch
                loadFailure = AppLoadGate.loadFailure(code, description)
                error.value = cantReachDetail(app, node)
            }
            return
        }
        if (code in retryableThroughNode && failedLoads < MAX_FAILED_LOADS) {
            failedLoads += 1
            OvenlightLog.i("${app.host}: error $code, checking the path again")
            advance(AppLoadGate.Event.LoadFailed)
            return openGate()
        }
        failedLoads = 0
        // Chromium's description is a code ("net::ERR_TOO_MANY_REDIRECTS"): the log keeps it, the page says it plainly.
        if (code !in retryableThroughNode) OvenlightLog.i("${app.host}: error $code, $description")
        if (code in retryableThroughNode) {
            // The computer answers but its pages don't load: the copy, which doesn't look for the
            // computer by itself, since that would only fail the same way, else that the page
            // couldn't load. Not Can't Reach: the gate has just reached the computer.
            scope.launch {
                if (showCopy(lookingForLive = false)) return@launch
                loadFailure = AppLoadGate.loadFailure(code, description)
                error.value = ConnectionCopy.pageFailed
            }
            return
        }
        loadFailure = AppLoadGate.loadFailure(code, description)
        error.value = ConnectionCopy.pageFailed
    }

    // Keep Warm

    /**
     * Shows the app's Keep Warm copy in place of the live page, when it has one, and reports
     * whether it does. A copy already open whose page is gone shows again where the person was
     * in it. A copy that opens looks for its computer (see [retryQuietly]), unless told not to,
     * which the caller starts. One that opens gives way, the live page staying, once
     * [stillWanted] says no as the page would clear.
     */
    private suspend fun showCopy(lookingForLive: Boolean = true, landing: String? = null, stillWanted: suspend () -> Boolean = { true }): Boolean {
        failShare()
        val keepWarm = keepWarm ?: return false
        // Unseen, the page that replaces it shows the copy (see [copyWhenGone]).
        if (destroyed || rendererGone) return false
        if (copyMade.value == null) {
            // One open for every call meanwhile, such as a Reload that cancels the gate opening
            // it: each goes on once the copy shows. A call cancelled meanwhile doesn't end it,
            // since another may be waiting for it.
            val opening = copyOpening ?: scope.async { openCopy(lookingForLive, landing, stillWanted) }.also { copyOpening = it }
            return opening.await()
        }
        error.value = null
        advance(AppLoadGate.Event.ShowCopy)
        if (!loaded.value && clearing == null) loadInCopy(listOf(landing ?: firstPage, view.url, returnTo), keepWarm)
        return true
    }

    private suspend fun openCopy(lookingForLive: Boolean, landing: String?, stillWanted: suspend () -> Boolean): Boolean {
        try {
            val keepWarm = keepWarm ?: return false
            if (!missCounted) {
                keepWarm.miss()?.let {
                    missCounted = true
                    pool.misses.note(it, app.host)
                }
            }
            // The page on screen gives way to an empty one before the copy answers, so it never
            // runs at the copy's address or under its label. One that doesn't, as when the
            // person's tap takes the empty page's place, stays live, and the copy doesn't open
            // this time.
            var replaced: String? = null
            val made = keepWarm.open(app.name, refused = { scope.launch { refused() } }) { server ->
                replaced = view.url
                !destroyed && stillWanted() && clearPage(server)
            } ?: return false
            if (destroyed) {
                keepWarm.close()
                return false
            }
            // The page's live connections close, and nothing the copy doesn't answer gets out.
            Core.clearRoute(routeKey)
            OvenlightLog.i("${app.host}: showing its copy")
            mutableCopyMade.value = made
            spellOut?.cancel()
            spellOut = scope.launch {
                try {
                    loaded.first { it }
                    mutableSpellsOutCopy.value = true
                    delay(CopyLabel.SPELLED_OUT_MILLIS)
                } finally {
                    mutableSpellsOutCopy.value = false
                }
            }
            // Only a page the copy stands in for: anything else, such as a blob: document the live
            // page made, is gone once the copy replaces it, so the live app starts over.
            returnTo = returnTo ?: replaced?.takeIf { url -> keepWarm.server?.let { copyStandsIn(it, url) } == true }
            copyLanding = null
            failedLoads = 0
            appDownLoads = 0
            copyLooksForLive = lookingForLive
            error.value = null
            advance(AppLoadGate.Event.ShowCopy)
            // A link the copy opens for, else a notification's page.
            val opensAt = landing ?: firstPage
            val page = loadInCopy(listOf(opensAt, returnTo), keepWarm)
            // Opened where it was going, the live app picks up there too.
            if (page == opensAt) returnTo = opensAt
            return true
        } finally {
            copyOpening = null
        }
    }

    /**
     * Whether the copy takes the place of [url]: a page at the app's own address, and never the
     * share's, which a load would send again with no tap.
     */
    private fun copyStandsIn(server: CopyServer, url: String): Boolean =
        withoutFragment(url) != sharedAddress && KeepWarm.address(url)?.let(server::serves) == true

    /** Loads the first of [pages] the copy holds, or the start page, and returns it. */
    private suspend fun loadInCopy(pages: List<String?>, keepWarm: KeepWarmSession): String {
        val page = pages.filterNotNull().firstOrNull(keepWarm::holds) ?: app.startURL.toString()
        loadAnew(page)
        return page
    }

    /**
     * Back to the live app, once the copy's page is gone (see [clearPage]) and what it sent
     * as it went has met the cleared route ([KeepWarm.drain]): its address goes to its computer
     * again. The next load replaces the empty page with the page the copy replaced, or where the
     * person moved on to in the copy (see [pageAfterCopy]). Until it has loaded, the placeholder
     * covers the page. False, the copy still open, when the empty page didn't load.
     */
    private suspend fun leaveCopy(): Boolean {
        val keepWarm = keepWarm ?: return false
        val node = node ?: return false
        if (leavingCopy) return false
        leavingCopy = true
        // The offer ends as the copy goes, and the next probe raises it again if it stays.
        mutableOffersLive.value = false
        try {
            liveAgainDue = loaded.value
            val before = view.url
            if (!clearCopysPage() || copyMade.value == null || destroyed) {
                keepWarm.server?.leaving = false
                // The copy's page again.
                if (copyMade.value != null && !destroyed && !loaded.value) showCopy()
                return false
            }
            delay(KeepWarm.drain)
            KeepWarmSession.untilLive(app.dataStoreID)
            if (copyMade.value == null || destroyed) return false
            // The empty page's address stands for the page it replaced, fragment and all.
            val current = view.url.takeIf { it != clearingPage } ?: before
            // A notification's page comes before the one the copy replaced.
            returnTo = pageAfterCopy(replaced = firstPage ?: returnTo, landing = copyLanding, current = current, held = keepWarm::holds)
                ?: app.startURL.toString()
            firstPage = null
            looking?.cancel()
            keepWarm.close()
            Core.setRoute(routeKey, node.id)
            mutableCopyMade.value = null
            spellOut?.cancel()
            mutableLookingForLive.value = false
            copyLanding = null
            unload()
            return true
        } finally {
            leavingCopy = false
        }
    }

    /**
     * [clearPage] as the copy leaves, while the address still goes to it. Once leaving, the copy
     * answers every page with an empty one and everything else with a refusal.
     */
    private suspend fun clearCopysPage(): Boolean {
        val server = keepWarm?.server ?: return true
        server.leaving = true
        unload()
        return clearPage(server)
    }

    /**
     * Replaces the page on screen with an empty one before the address goes between [server]'s
     * copy and the live app, and returns whether it loaded within [CLEARING_WAIT]. WebView runs a
     * page's scripts until the next page commits, so the page from before would run on at the
     * other side: a live page at the copy's address, under its label, or a copy page whose app
     * retries a failed save every second or so landing on the live app a change the copy turned
     * down, made from what the copy showed. The interceptor answers the empty page, which sends
     * nothing. It takes the page's own address when the copy answers that, else the start
     * page's: a document the page moved to elsewhere, such as a blob: one it made, would load
     * again in its place, or not at all. A view with no page yet has nothing to replace.
     */
    private suspend fun clearPage(server: CopyServer): Boolean {
        val current = view.url ?: return true
        val page = current.takeIf { copyStandsIn(server, it) } ?: app.startURL.toString()
        endClearing(false)
        val done = CompletableDeferred<Boolean>()
        clearingPage = withoutFragment(page)
        clearingStarted = false
        clearing = done
        loadAnew(page, keepFragment = false)
        val cleared = withTimeoutOrNull(CLEARING_WAIT) { done.await() }
        if (clearing === done) endClearing(false)
        // A page that holds its renderer past the wait has the empty page finish later, whether
        // it committed in time or not, with the copy given up. Leaving loads the copy's page
        // again in its place (see [leaveCopy]).
        clearingLate = cleared == null && copyMade.value == null
        return cleared ?: false
    }

    /** The empty page loaded, or it didn't (see [clearPage]). */
    private fun endClearing(loaded: Boolean) {
        val done = clearing ?: return
        clearing = null
        done.complete(loaded)
    }

    /**
     * A copy on screen looks for its computer. One that shows because the computer answers but
     * its pages don't load looks once, for as long as Try again does, as reopening the app's
     * error screen tried again: looking on would only fail the same way.
     */
    private fun watchForLive() {
        if (copyMade.value == null || node == null || leavingCopy) return
        val until = if (copyLooksForLive) null else TimeSource.Monotonic.markNow() + KeepWarm.lookAgain
        gateJob?.cancel()
        gateJob = scope.launch { retryQuietly(until) }
    }

    /**
     * A live page back on screen whose computer no longer answers gives way to its copy, when
     * there is one: the page could only fail to change anything. The page stays on screen
     * meanwhile, so the node gets 30 seconds to connect, or the phone to come online. A computer
     * its network lists offline ([MembershipNode.isListedOffline]) or that missed a moment ago
     * ([MembershipNode.missedLately]) gets one probe, and one nothing is known of gets 5 seconds
     * of probes, from a second in. A page carrying a share gets the gate's 10 seconds
     * whatever is known, since the copy would drop the share. A page the person has touched since
     * it came back stays, and so does one they're using ([personIsUsing]): with their activation,
     * or their own text still in it, until the next return checks again.
     * Each probe that misses counts as a call that missed ([probeMissed]), so the page says it can't
     * reach the computer as its calls would, and a page that stays goes on looking as [watchCalls]
     * does. A page that can still take its copy (it has one, and no touch since it came back) says
     * nothing before it: its miss counts only once the copy is turned down, from that probe's own
     * question. A node retrying past its first look has asked the computer itself, as two probes
     * would: once a look of its fails while the check watches, the phone online at every step, that
     * decides as the probes do, and otherwise the 30 seconds do (the gate's 10 at least for a page
     * carrying a share). A probe that reaches the computer clears the label, with Live again, and a
     * call or a look that reached it since the return keeps the page live. Returns whether it
     * started.
     */
    private fun checkStillLive(): Boolean {
        val node = node ?: return false
        if (mutableGate.value != AppLoadGate.Ready || copyMade.value != null) return false
        liveCheck?.cancel()
        val back = SystemClock.elapsedRealtime()
        liveCheck = scope.launch {
            val start = TimeSource.Monotonic.markNow()
            var probingSince: TimeMark? = null
            var knownAway = false
            // A miss that counts once the copy is turned down: none shows as a copy takes over.
            var heldMiss: TimeMark? = null
            // The node's look as the check first waited, and the phone online at every step since.
            var firstLook: Int? = null
            var online = true
            while (true) {
                delay(1_000)
                if (copyMade.value != null || mutableGate.value != AppLoadGate.Ready || destroyed) return@launch
                when (AppLoadGate.liveLook(node.state.value, TailnetCore.online.value)) {
                    // As [watchCalls] stops: the node's own screen says what's wrong.
                    LiveLook.Stop -> return@launch endCalls()
                    LiveLook.Probe -> {
                        // Read before the first probe, whose own miss would count.
                        if (probingSince == null) knownAway = node.missedLately(app.host) || node.isListedOffline(app.host)
                        val since = probingSince ?: TimeSource.Monotonic.markNow().also { probingSince = it }
                        val asked = TimeSource.Monotonic.markNow()
                        val reach = node.canReach(app)
                        // The page may have left the screen, or Ovenlight left, while the probe was out
                        // ([endLiveCheck]), where its miss would say nothing to anyone.
                        ensureActive()
                        if (copyMade.value != null || mutableGate.value != AppLoadGate.Ready || destroyed) return@launch
                        // A call or Try again's look reached the computer while the probe was out: it isn't gone.
                        if (mutableCalls.value.reachedAt?.let { it.elapsedNow() < asked.elapsedNow() } == true) return@launch
                        when (reach) {
                            Reach.Reached -> return@launch callsReached()
                            // The share ended: the node's own look takes the app away.
                            Reach.NotInvited -> return@launch endCalls()
                            Reach.Unreachable -> if (keepWarm?.hasCopy == true && view.lastTouch?.let { it >= back } != true) {
                                heldMiss = heldMiss ?: asked
                            } else {
                                probeMissed(heldMiss ?: asked)
                                heldMiss = null
                            }
                        }
                        val carriesShare = pendingShare != null
                        val limit = if (carriesShare) AppLoadGate.reachTimeout else AppLoadGate.liveReachTimeout
                        if ((knownAway && !carriesShare) || since.elapsedNow() >= limit) break
                    }
                    LiveLook.Wait -> {
                        probingSince = null
                        online = online && TailnetCore.online.value
                        val look = nodeLook()
                        val first = firstLook ?: look.also { firstLook = it }
                        val waited = start.elapsedNow()
                        if (waited >= AppLoadGate.nodeTimeout ||
                            online && look > first && nodeAsked() && (pendingShare == null || waited >= AppLoadGate.reachTimeout)
                        ) {
                            // A call or Try again's look reached the computer since the return: it isn't gone.
                            if (mutableCalls.value.reachedAt?.let { it.elapsedNow() < start.elapsedNow() } == true) return@launch
                            // Said at once, as at 30 seconds: the node's two failed looks are the second
                            // miss a probe's would wait [CallWatch.confirm] for.
                            heldMiss = if (waited >= CallWatch.confirm) start else TimeSource.Monotonic.markNow() - CallWatch.confirm
                            break
                        }
                    }
                }
            }
            // Asked again as the copy would clear the page, since getting it ready takes a while.
            val untouched: suspend () -> Boolean = { !personIsUsing(since = back) }
            if (copyMade.value != null || mutableGate.value != AppLoadGate.Ready || destroyed) return@launch
            if (keepWarm?.hasCopy == true && untouched() && showCopy(stillWanted = untouched)) {
                // The copy's label says it now.
                endCalls()
                return@launch watchForLive()
            }
            // The page stays live: its looks go on while it's on screen, as after a call that missed.
            ensureActive()
            heldMiss?.let { if (mutableCalls.value.reachedAt?.let { r -> r.elapsedNow() < start.elapsedNow() } != true) probeMissed(it) }
            if (mutableCalls.value.missedSince != null) watchCalls()
        }
        return true
    }

    /**
     * A probe of the return's check that missed, asked at [asked], as a call that missed then: the
     * label comes once nothing has reached the computer for [CallWatch.confirm], as a silent
     * computer's probe takes longer than that to miss. One that missed sooner waits for the next.
     * Only with a node that has asked the computer ([nodeAsked]): an offline phone is the phone's to
     * say, not the computer's. While Try again looks, its own look's answer says it.
     */
    private fun probeMissed(asked: TimeMark) {
        if (!nodeAsked()) return
        mutableCalls.value.missed(asked)?.let { mutableCalls.value = it }
        if (!mutableCalls.value.looking) mutableCalls.value = mutableCalls.value.lookMissed()
    }

    /**
     * Whether the node has asked the computer, which the phone being offline or the node being down
     * can't: ready, or retrying past its first look (up, with no computer answering it, and not a
     * first handshake lost), with the phone online.
     */
    private fun nodeAsked(): Boolean {
        val state = node?.state?.value
        return TailnetCore.online.value && (state == NodeState.Ready || state is NodeState.Retrying && state.attempt >= 2)
    }

    /** The node's look that failed last as it comes up ([NodeState.Retrying]), or 0. */
    private fun nodeLook() = (node?.state?.value as? NodeState.Retrying)?.attempt ?: 0

    /**
     * The page left the screen, or Ovenlight left: the check ends, since off screen it would
     * swap a pooled page for its copy, and away it would count the time away against the
     * computer. So does the look after a call that missed (see [CallWatch.paused]). The next
     * [appeared] starts both again.
     */
    internal fun endLiveCheck() {
        liveCheck?.cancel()
        callLook?.cancel()
        mutableCalls.value = mutableCalls.value.paused()
    }

    /**
     * A change the copy turned down. Only one the person made says "Not saved": within a few
     * seconds of their touch on the page or their key or edit in a field ([PageBridge.keyAt]),
     * or while they use it ([personIsUsing]). The page's own requests pass without a word, such
     * as a read an app sends as a POST, or a save while its own field has focus.
     */
    private suspend fun refused() {
        if (!personIsUsing(keys = true)) return
        mutableRefusedWrites.value += 1
    }

    /**
     * Whether the person is using the page: touched it at [since] or after, by default under
     * [TOUCH_WINDOW_MILLIS] ago, or with [keys] pressed a key or edited in a field that takes
     * text then, or the page has their activation, or their own text is at stake in it
     * ([PageUse.textAtStake]). The touch is read first, so a touch answers without waiting on a
     * busy page, and again last, so one that comes while the page answers counts.
     */
    private suspend fun personIsUsing(since: Long = SystemClock.elapsedRealtime() - TOUCH_WINDOW_MILLIS + 1, keys: Boolean = false): Boolean {
        fun touched() = view.lastTouch?.let { it >= since } == true || keys && bridge.keyAt?.let { it >= since } == true
        if (touched()) return true
        return using(false, readUse(view), bridge.edited) || touched()
    }

    /**
     * Try again or Reload over a copy: looks for the computer at once and for a while, as the
     * copy's label says, and goes live once it answers. If it doesn't, the copy stays as it was,
     * with no alert, since the copy already says the computer can't be reached. A node that
     * failed starts again from here, since the copy hides the node's own Try again.
     */
    private fun lookAgain() {
        val node = node ?: return
        if (node.state.value is NodeState.Failed) scope.launch { node.restart() }
        mutableLookingForLive.value = true
        mutableOffersLive.value = false
        looking?.cancel()
        looking = scope.launch {
            delay(KeepWarm.lookAgain)
            mutableLookingForLive.value = false
        }
        watchForLive()
    }

    // The live page's calls

    /**
     * One of the live page's own calls to its host reached the computer or didn't, as the core's
     * proxy saw it ([TailnetCore.called]). One that missed starts a look for the computer; the
     * chrome says it can't be reached only once a look still can't, a moment later (see
     * [CallWatch]). Only a live page on screen counts: a copy's calls never reach the core, the
     * gate speaks for a page still loading, and the look on return checks a page that was away.
     */
    internal fun called(reached: Boolean) {
        if (reached) return callsReached()
        if (!loaded.value || copyMade.value != null || mutableGate.value != AppLoadGate.Ready || node == null || destroyed ||
            !shown || pool.timersPaused
        ) {
            return
        }
        mutableCalls.value.missed(TimeSource.Monotonic.markNow())?.let {
            mutableCalls.value = it
            watchCalls()
        }
    }

    /**
     * The chrome's Try again: looks at once, and the label says so until the look's answer. The
     * page stays as it is, so nothing typed in it is lost. A node that failed starts again from
     * here, as under a copy (see [lookAgain]), and so does one its app's computer hasn't answered
     * since it started ([MembershipNode.restartIfUnheard]).
     */
    fun tryCallsAgain() {
        val node = node ?: return
        if (!mutableCalls.value.failing) return
        if (node.state.value is NodeState.Failed) scope.launch { node.restart() }
        node.restartIfUnheard(app.host)
        mutableCalls.value = mutableCalls.value.copy(looking = true)
        watchCalls()
    }

    /**
     * Looks for the computer every few seconds while a call's miss stands and the page is on
     * screen. A node that isn't ready gets [AppLoadGate.nodeTimeout] before its looks count (see
     * [AppLoadGate.liveLook]), except that Try again's look takes a look of the node's that failed
     * since the tap, once it has asked the computer ([nodeAsked]), as its answer.
     */
    private fun watchCalls() {
        val node = node ?: return
        callLook?.cancel()
        val tapped = nodeLook()
        callLook = scope.launch {
            val start = TimeSource.Monotonic.markNow()
            while (mutableCalls.value.missedSince != null && shown && !destroyed) {
                when (AppLoadGate.liveLook(node.state.value, TailnetCore.online.value)) {
                    LiveLook.Stop -> return@launch endCalls()
                    LiveLook.Probe -> {
                        val reach = if (nodeMayCarry) node.canReach(app) else Reach.Unreachable
                        // The page may have left the screen, or Ovenlight left, while the look was out
                        // ([endLiveCheck]), where its miss would say nothing to anyone.
                        ensureActive()
                        if (mutableCalls.value.missedSince == null) return@launch
                        when (reach) {
                            Reach.Reached -> return@launch callsReached()
                            // The owner stopped sharing it: Ovenlight takes the app away, as a look at the load does.
                            // One still being claimed stays, and its calls go on failing until the claim.
                            Reach.NotInvited -> {
                                pool.guests.accessEnded(listOf(app))
                                if (!pool.guests.isClaiming(app)) return@launch
                                mutableCalls.value = mutableCalls.value.lookMissed()
                            }
                            Reach.Unreachable -> mutableCalls.value = mutableCalls.value.lookMissed()
                        }
                    }
                    LiveLook.Wait -> if (start.elapsedNow() >= AppLoadGate.nodeTimeout || mutableCalls.value.looking && nodeAsked() && nodeLook() > tapped) {
                        mutableCalls.value = mutableCalls.value.lookMissed()
                    }
                }
                delay(AppLoadGate.quietRetryInterval)
            }
        }
    }

    private fun callsReached() {
        val wasFailing = mutableCalls.value.failing
        callLook?.cancel()
        mutableCalls.value = mutableCalls.value.reached(TimeSource.Monotonic.markNow())
        if (wasFailing) mutableBackLive.value += 1
    }

    private fun endCalls() {
        callLook?.cancel()
        mutableCalls.value = CallWatch()
    }

    /** The page on screen no longer counts as loaded, nor does what its calls found. */
    private fun unload() {
        loaded.value = false
        drawn.value = false
        drawing?.cancel()
        unloads += 1
        documents += 1
        endCalls()
    }

    /**
     * Marks the page drawn once it has content on screen ([awaitDrawn]): it has painted text or an
     * image, which a blank document hasn't, and on a later open the background it showed last time
     * ([remembered]), and a frame holding it is drawn. Its look is read again
     * as it shows, and watched until it settles a second later ([settle]). One that has gone meanwhile doesn't
     * count. [atLoad]: the look script's answer at the load, the first one asked.
     *
     * What the next open starts in is remembered from two readings alone: the one as the page
     * shows, and the one a second later, each under the appearance it was asked in. Never from a
     * later page, a later load, a page on its way out, or a reading in another appearance, whose
     * colors aren't the ones this page opens in.
     *
     * While a navigation of the page's own is under way ([navigating]) it doesn't show, its cap
     * and the backstop included: the next document's commit ends this wait and its load starts
     * its own, and one that ends with no page, or never says, leaves this one to go on for the
     * document still there. [documents]: the document [atLoad] was read in.
     */
    private fun showOnceDrawn(atLoad: String?, documents: Int) {
        drawing?.cancel()
        drawing = scope.launch {
            var answer = atLoad
            // Only a frame drawn in a window counts: out of one, as a share or a page made before
            // its app opens loads, WebView draws nothing, and the wait starts again as it joins one.
            do {
                awaitAttached()
                awaitDrawn(
                    ready = { !navigating && PageLook.readyToShow(answer ?: view.evaluate(PageLook.revealScript), remembered).also { answer = null } },
                    frame = {
                        suspendCancellableCoroutine { done ->
                            view.postVisualStateCallback(documents.toLong(), object : WebView.VisualStateCallback() {
                                override fun onComplete(requestId: Long) { if (done.isActive) done.resume(Unit) }
                            })
                        }
                    },
                )
            } while (!view.isAttachedToWindow || navigating)
            // A renderer that never answers doesn't keep the cover up: past the backstop the page shows as it is.
            if (withTimeoutOrNull(REVEAL_BACKSTOP_MILLIS) { readLookAgain(documents, remember = true) } == false) return@launch
            drawn.value = true
            if (settle(documents)) readLookAgain(documents, remember = true)
        }
    }

    private suspend fun awaitAttached() {
        if (view.isAttachedToWindow) return
        suspendCancellableCoroutine { done ->
            val listener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    view.removeOnAttachStateChangeListener(this)
                    if (done.isActive) done.resume(Unit)
                }
                override fun onViewDetachedFromWindow(v: View) = Unit
            }
            view.addOnAttachStateChangeListener(listener)
            done.invokeOnCancellation { view.removeOnAttachStateChangeListener(listener) }
        }
    }

    /** Watches the look for a second after a load of [documents] that came once the page had shown, for a page that sets its colors by script soon after. */
    private fun settleLater(documents: Int) {
        drawing?.cancel()
        drawing = scope.launch { settle(documents) }
    }

    /** Reads the look about every frame for a second, so the band follows a page that changes its colors as it shows. False once the page has gone. */
    private suspend fun settle(documents: Int): Boolean {
        val until = SystemClock.elapsedRealtime() + LOOK_SETTLES_MILLIS
        while (SystemClock.elapsedRealtime() < until) {
            delay(LOOK_WATCH_MILLIS)
            if (!readLookAgain(documents)) return false
        }
        return true
    }

    /**
     * The page's look, read again unless it has gone, and with [remember], saved for the next
     * open under the appearance it was asked in, unless that changed before the answer came or
     * the app has gone ([destroyed]), when nothing is. False once the page has gone.
     */
    private suspend fun readLookAgain(documents: Int, remember: Boolean = false): Boolean {
        val dark = isNight()
        val again = view.evaluate(PageLook.script)
        if (destroyed || this.documents != documents) return false
        if (PageLook.isBlank(again)) return true
        val read = PageLook.read(again) ?: return true
        look.value = read
        if (remember && isNight() == dark && !navigating) tint.remember(read, app, dark)
        return true
    }

    /** Whether the page's context is in dark mode: the activity's on screen, else the application's. */
    private fun isNight() = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    // Leaving

    /**
     * Writes its profile's cookies to disk, which WebView otherwise does on its own delay, so a
     * sign-in the page just made outlives the process ending soon after.
     */
    fun flushCookies() = WebViewCompat.getProfile(view).cookieManager.flush()

    /** The pool dropped this page: its route goes nowhere, its view stops and goes. */
    internal fun destroy() {
        failShare()
        destroyed = true
        // A reading still to come writes no color back for an app that has gone (see [readLookAgain]).
        drawing?.cancel()
        feedback.value = null
        edges.destroy()
        gateJob?.cancel()
        liveCheck?.cancel()
        looking?.cancel()
        callLook?.cancel()
        endClearing(false)
        // What its copy's page still sends meets the cleared route (see KeepWarmSession.drop).
        keepWarm?.drop()
        downloads.cancel()
        bridge.close()
        Core.clearRoute(routeKey)
        flushCookies()
        view.stopLoading()
        (view.parent as? android.view.ViewGroup)?.removeView(view)
        view.destroy()
        detach()
    }

    // It does override onRenderProcessGone: androidx.webkit's check also flags every call to
    // WebViewClient's constructor, which Kotlin's supertype call is (as in DebugLaunch).
    @SuppressLint("MissingOnRenderProcessGone")
    private inner class Client : WebViewClient() {
        /** The copy, while it shows: off the main thread, so the server is read as it is now. */
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            if (request.isForMainFrame) {
                mainFrameRequest = withoutFragment(request.url.toString()) to request.method
                edges.mainFrameRequested(request)
            }
            return emptyPage(request) ?: (if (BuildConfig.DEBUG) testAnswers?.invoke(request) else null) ?: keepWarm?.server?.answer(request)
        }

        /**
         * The empty page of an opening that gave up on it finished after all: the page from
         * before is gone, so the page loads again through the gate, which opens the copy, the
         * live app, or its live failure.
         */
        private fun emptyPageCameLate() {
            OvenlightLog.i("${app.host}: the empty page came after its copy gave up, loading again")
            scope.launch {
                copyOpening?.await()
                if (!destroyed && copyMade.value == null) restart()
            }
        }

        /** The empty page [clearPage] loads, which nothing else answers. */
        private fun emptyPage(request: WebResourceRequest): WebResourceResponse? {
            val page = clearingPage
            if (clearing == null || !request.isForMainFrame || request.method != "GET" || withoutFragment(request.url.toString()) != page) return null
            return CopyServer.response(CopyServer.emptyPage())
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val overridden = edges.shouldOverrideUrlLoading(request)
            // The page's own loads only: WebView never asks about Ovenlight's or Back, and a tap
            // carries a gesture. A redirect is part of a navigation already counted, and carries
            // no gesture even after a tap. Refused, the page stays as it is, as in Chrome.
            if (!overridden && request.isForMainFrame && !request.hasGesture() && !request.isRedirect && !navigations.next()) {
                if (navigations.count == PageNavigations.LIMIT + 1) {
                    OvenlightLog.i("${app.host}: over ${PageNavigations.LIMIT} navigations in ${PageNavigations.window}, refusing them")
                }
                return true
            }
            // The computer answered.
            if (request.isForMainFrame && request.isRedirect && shareStarted) pendingShare = null
            if (request.isForMainFrame && !overridden) navigatingSince = SystemClock.elapsedRealtime()
            return overridden
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            this@AppPage.view.pageChanges += 1
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            navigationFailed = false
            navigatingSince = null
            // Only the tapped page skips the cache ([load]): any other goes as ever, the tap still
            // pinned or not, Back and history.back() included, which shouldOverrideUrlLoading never sees.
            if (url?.let(::withoutFragment) != pinnedTap?.page) view.settings.cacheMode = WebSettings.LOAD_DEFAULT
            if (shareStarted && !shareCommitted) shareLanding = true
            shareCommitted = shareStarted
            val empty = url?.let(::withoutFragment) == clearingPage
            if (empty && (clearing != null || clearingLate)) {
                clearingStarted = true
                // The page from before is gone, and the placeholder covers the empty one.
                unload()
            } else if (clearing != null && copyMade.value == null) {
                // As the copy opens, a page of the live app's own took the empty page's place.
                endClearing(false)
            } else {
                clearingLate = false
            }
            documents += 1
            // A wait for the page before to show is over: this one's load starts its own.
            if (!drawn.value) drawing?.cancel()
            bridge.documentStarted()
            edges.pageStarted(url)
            capture.documentChanged()
        }

        override fun onPageFinished(view: WebView, url: String?) {
            // Committed or dropped, as a 204 is, the navigation has ended: but not by a fragment
            // move of the document still there, which WebView finishes at once as its load goes on.
            val moved = url != null && '#' in url && withoutFragment(url) == view.url?.let(::withoutFragment) && view.progress < 100
            if (!moved) navigatingSince = null
            edges.pageFinished(url)
            bridge.documentFinished()
            if (backFromFailedShare()) return
            // The empty page ends the wait for it, or, finishing after the wait gave up, loads the
            // page again. Only one that committed counts: WebView also finishes a load it dropped,
            // with no commit before. As the copy leaves, nothing else counts, and as it opens, a
            // page of the live app's own loads live as ever.
            val empty = clearingStarted && url?.let(::withoutFragment) == clearingPage
            if (clearing != null) {
                if (empty) return endClearing(true)
                if (copyMade.value != null) return
            } else if (clearingLate && empty) {
                clearingLate = false
                return emptyPageCameLate()
            }
            if (navigationFailed || url == null || url == "about:blank" || destroyed) return
            if (shareStarted && !shareCommitted && pendingShare != null && view.progress == 100) {
                // The app answered with no page, as a 204 does: WebView commits nothing, and what's
                // on screen stays. With nothing on screen, the app's start page comes. It finishes at
                // the address its redirects led to, so what makes it the share's is that nothing has
                // committed since the share went and nothing is still loading. A load still going
                // means this finish is one the share dropped, an earlier page's or share's.
                pendingShare = null
                if (!loaded.value) loadStart()
                return
            }
            if (!loaded.value && clearHistoryOnLoad) {
                // The app-down page, or a lost load's error page, never counts, and Back never returns to it.
                clearHistoryOnLoad = false
                view.clearHistory()
            }
            if (shareLanding) {
                shareLanding = false
                sharedIndex = view.copyBackForwardList().currentIndex
            }
            val unloads = unloads
            val documents = documents
            // The history item's own, unless a next page has already taken its place.
            val item = view.copyBackForwardList().currentItem?.takeIf { withoutFragment(it.url) == withoutFragment(url) }
            val byGet = loadedByGet(mainFrameRequest, url, item?.originalUrl, sharedAddress)
            val landed = pendingShare.takeIf { shareStarted && shareCommitted }
            val atLoad: (String?) -> Unit = atLoad@{
                // An error that came meanwhile, the app-down one among them, has been seen to, and
                // a page that has since gone no longer counts.
                if (destroyed || navigationFailed || this@AppPage.unloads != unloads) return@atLoad
                // Only now has the share got there, unless this is the connector's 502, which WebView
                // may finish before it reports the error.
                if (landed != null && pendingShare === landed) {
                    if (PageLook.appIsDown(it)) shareLoadFailed() else pendingShare = null
                }
                if (backFromFailedShare() || PageLook.isBlank(it)) return@atLoad
                val inCopy = copyMade.value != null
                // A reading of a document another has since replaced says nothing of the one on
                // screen, whose own finish reads it. The page's bookkeeping below still counts.
                val onScreen = this@AppPage.documents == documents
                if (!loaded.value && !inCopy && PageLook.appIsDown(it)) {
                    if (!onScreen) return@atLoad
                    navigationFailed = true
                    return@atLoad appIsDown()
                }
                if (onScreen) {
                    look.value = PageLook.decoded(it)
                    loaded.value = true
                    if (!drawn.value) showOnceDrawn(atLoad = it, documents) else settleLater(documents)
                }
                // Only a page that counts starts the tries over: an app-down one keeps its count.
                error.value = null
                failedLoads = 0
                appDownLoads = 0
                if (!inCopy) {
                    // A POST's own answer is no page to load again, nor the share's.
                    if (byGet && landed == null) livePage = url
                    if (lostLoads > 0 && cameBack == null) cameBack = SystemClock.elapsedRealtime()
                    if (returnTo != null && liveAgainDue || liveAgainCarried) mutableBackLive.value += 1
                    returnTo = null
                    liveAgainCarried = false
                    firstPage = null
                    // Its redirects included.
                    if (item?.originalUrl?.let(::withoutFragment) == pinnedTap?.page) endTap()
                    keepWarm?.refreshIfDue()
                } else if (copyLanding == null) {
                    copyLanding = url
                }
                fragmentAfterLoad?.let { page ->
                    fragmentAfterLoad = null
                    view.loadUrl(page)
                }
            }
            view.evaluateJavascript(PageLook.script) { answer -> testHoldsAtLoad?.invoke { atLoad(answer) } ?: atLoad(answer) }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            navigationFailed = true
            navigatingSince = null
            if (clearing != null) {
                endClearing(false)
                // As the copy opens, a load of the live page's own fails live as ever.
                if (copyMade.value != null || withoutFragment(request.url.toString()) == clearingPage) return
            }
            failed(error.errorCode, error.description.toString(), request.url.toString(), request.method)
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            // The copy's own 404 and 503 are its answers, not the computer's.
            if (!request.isForMainFrame || copyMade.value != null) return
            val header = response.responseHeaders?.entries?.firstOrNull { it.key.equals(ConnectorError.header, ignoreCase = true) }?.value
            // The tapped page's node is another: nothing of it loads, and the host's node changed. Its
            // reload too, which WebView sends with the tap's header after the tap ended. Only for a load
            // that named a node: an app's own answer carries one through an older connector.
            val namedNode = request.requestHeaders?.keys?.any { it.equals(NODE_HEADER, ignoreCase = true) } == true
            if (namedNode && response.statusCode == 409 && header?.trim() == ConnectorError.OtherNode.code) {
                navigationFailed = true
                view.stopLoading()
                endTap()
                firstPage = null
                return pool.otherNode(app)
            }
            val down = AppLoadGate.appIsDown(response.statusCode, header)
            if (down) shareLoadFailed()
            if (!loaded.value && down) {
                // The page's script found it first.
                if (navigationFailed) return
                navigationFailed = true
                view.stopLoading()
                return appIsDown()
            }
            // A shared app answering 403 may have been unshared: ask its connector once.
            if (app.isShared && response.statusCode == 403) scope.launch { pool.guests.verifyAccess(app) }
        }

        /** Only the proxy's own challenge, for this view's own profile, gets the route key and secret. */
        override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String?, realm: String?) {
            val profile = runCatching { WebViewCompat.getProfile(view).name }.getOrNull()
            val credential = ProxyChallenge.answer(host, realm, profile, profileName, TailnetCore.proxyRealm, TailnetCore.proxySecret)
            if (credential != null) handler.proceed(credential.routeKey, credential.secret) else handler.cancel()
        }

        /**
         * The page's renderer is gone (the system reclaimed it, or it crashed). On screen the app
         * starts over in a new view; off screen the pool drops it, and the next open starts over.
         */
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            OvenlightLog.w("${app.host}: the page's renderer went (crashed: ${detail.didCrash()})")
            failShare()
            // Downloads need no renderer, and replacing the view would end them and their route.
            // A copy's page starts over in its copy.
            val copy = copyMade.value?.let { ShownCopy(copyLooksForLive, returnTo, seen = loaded.value, tap = pinnedTap) }
            // Off screen, locked or away it starts over at the next open, so only an end the person saw counts.
            pool.rendererEnds.ended(app.id, seen = edges.visible)
            if (isDownloading && !shown) {
                rendererGone = true
                copyWhenGone = copy
            } else {
                // The new view can't carry on what this one fetches, so the person hears it stopped.
                downloads.cancel(saying = true)
                pool.replace(this@AppPage, copy)
            }
            return true
        }
    }

    /**
     * What holds a copy whose computer answers ([hold]): the person's [touch], and their own
     * [text] at stake ([PageUse.textAtStake]), for which the label offers to go live, touched or
     * not.
     */
    internal data class Hold(val touch: Boolean, val text: Boolean)

    /**
     * What [useScript] reads of a page. [active]: it has the person's activation from the
     * last few seconds, which TalkBack's clicks and key presses give as touches do. [frame]:
     * focus is in a frame that can't be read, from elsewhere, which may hold their text.
     * [text]: a field that takes text holds some ([useScript] says which).
     */
    internal data class PageUse(val active: Boolean = false, val frame: Boolean = false, val text: Boolean = false) {
        /** The person's own text is in the page: they [edited] it since it loaded and a field still holds text, or a frame that can't be read has focus. */
        fun textAtStake(edited: Boolean) = frame || edited && text
    }

    companion object {
        private const val MAX_FAILED_LOADS = 2

        /** Names the app node a request is only for, by its stable ID (connector's nodeHeader). */
        const val NODE_HEADER = "Ovenlight-Node"

        /** Can't Reach's words for [app], which on a node Tailnet Lock keeps out say how to let it in. */
        fun cantReachDetail(app: WebApp, node: MembershipNode?) = ConnectionCopy.cantReachDetail(app, lockedOut = node?.isLockedOut == true)

        /** Lost loads this close to the page's coming back count together (see [failed]). */
        private val lossesTogether = 60.seconds

        /** See [opened]: a loaded page counts only live, never as a Keep Warm copy, an error or Can't Reach. */
        fun opened(loaded: Boolean, copyMade: Instant?, error: String?, cantReach: Boolean, callsFailing: Boolean): Boolean =
            loaded && copyMade == null && error == null && !cantReach && !callsFailing

        /** See [reopened]: a page that didn't load tries again, unless its renderer keeps ending. */
        fun retriesOnReopen(loaded: Boolean, unreachable: Boolean, error: String?, rendererStopped: Boolean): Boolean =
            !loaded && !rendererStopped && (unreachable || error != null)

        /**
         * See [livePage]: whether a GET other than the share at [shared] loaded the page that
         * finished at [url], from the latest main-frame [request] WebView asked about, which can
         * be the next page's already. WebView asks nothing of a redirect's hops, so a page a GET
         * was redirected to matches by its history item's [originalUrl]: a GET's redirects stay
         * GETs, and a share's page is the share's wherever it was redirected.
         */
        fun loadedByGet(request: Pair<String, String>?, url: String?, originalUrl: String?, shared: String?): Boolean {
            val (address, method) = request ?: return false
            if (method != "GET" || address == shared) return false
            return address == url?.let(::withoutFragment) || address == originalUrl?.let(::withoutFragment)
        }

        /** How long the empty page that takes a page's place may take to load (see [clearPage]). */
        internal val CLEARING_WAIT = 5.seconds

        /** How long after the person's touch a change the copy turns down counts as theirs (see [refused]), and after their tap or key a trip to another site opens unasked (PageEdges.trip), Claude's app included ([handsToClaude]). */
        internal const val TOUCH_WINDOW_MILLIS = 10_000L

        /**
         * Where the live app picks up after its copy: where the person moved on to in the copy,
         * when the copy held that page, else the page the copy replaced, or the one it opened on.
         * A page the copy didn't hold, which a link or a GET form asked for, would carry to the
         * live app something done in the copy.
         */
        fun pageAfterCopy(replaced: String?, landing: String?, current: String?, held: (String) -> Boolean): String? {
            if (landing != null && current != null && current != landing && held(current)) return current
            return replaced ?: landing
        }

        /** [url] without its fragment. */
        fun withoutFragment(url: String): String = url.substringBefore('#')

        /**
         * What holds a copy whose computer answers, if anything: the person's touch on the page
         * in the last 10 seconds ([touched]) or the page's activation, and their own text at
         * stake, which [edited] says they typed.
         */
        internal fun hold(touched: Boolean, use: PageUse, edited: Boolean): Hold? =
            Hold(touch = touched || use.active, text = use.textAtStake(edited)).takeIf { it.touch || it.text }

        /**
         * Whether the person is using a page ([personIsUsing]): [touched] it lately (for Not
         * saved, a key or an edit of theirs counts too), or it has their activation, or their own
         * text is at stake in it, which [edited] says they typed.
         */
        internal fun using(touched: Boolean, use: PageUse, edited: Boolean) = touched || use.active || use.textAtStake(edited)

        /**
         * Reads [PageUse] of a page. Text is a character besides spaces, or a number field's
         * partial entry, such as "-", in a field the person can edit (not readonly or disabled),
         * hidden ones included, in the page, its open shadow roots and its frames of the app's
         * own origin. Fields that take no text ([TAKES_NO_TEXT]) and those a picker fills
         * ([PICKED_TYPES]) never count. Focus is read only for the frame that can't be read.
         */
        val useScript = """
            (() => {
                const active = !!navigator.userActivation?.isActive;
                let frame = false;
                let e = document.activeElement;
                while (e?.shadowRoot?.activeElement || e?.tagName === 'IFRAME') {
                    if (e.tagName !== 'IFRAME') { e = e.shadowRoot.activeElement; continue; }
                    let inner = null;
                    try { inner = e.contentDocument?.activeElement; } catch {}
                    if (!inner) { frame = true; break; }
                    e = inner;
                }
                const filled = f => f.tagName === 'INPUT' || f.tagName === 'TEXTAREA'
                    ? f.value.trim() !== '' || !!f.validity?.badInput
                    : (f.textContent ?? '').trim() !== '';
                const field = f => !f.readOnly && !f.disabled && (f.tagName === 'TEXTAREA' ||
                    f.tagName === 'INPUT' && !$TAKES_NO_TEXT.includes(f.type) && !$PICKED_TYPES.includes(f.type) ||
                    f.tagName !== 'INPUT' && f.isContentEditable && !f.parentElement?.isContentEditable);
                const inner = f => { try { return f.tagName === 'IFRAME' ? f.contentDocument : null; } catch { return null; } };
                const holds = root => [...root.querySelectorAll('*')].some(f =>
                    field(f) && filled(f) || !!f.shadowRoot && holds(f.shadowRoot) || !!inner(f) && holds(inner(f)));
                return { active, frame, text: holds(document) };
            })()
        """.trimIndent()

        /** Input types that take no text. The page script's edits leave them out too (PageBridge.script). */
        internal const val TAKES_NO_TEXT = "['button', 'checkbox', 'color', 'file', 'hidden', 'image', 'radio', 'range', 'reset', 'submit']"

        /** Date and time types, which a picker fills and a page often sets to today. */
        private const val PICKED_TYPES = "['date', 'time', 'datetime-local', 'month', 'week']"

        /** Reads [useScript] of [view]'s page. A page that doesn't answer within 2 seconds, busy with a long task, says nothing. */
        internal suspend fun readUse(view: WebView): PageUse = withTimeoutOrNull(2.seconds) {
            suspendCancellableCoroutine { done ->
                view.evaluateJavascript(useScript) { answer ->
                    val read = runCatching { parseJSON(answer) as? JsonObject }.getOrNull()
                    fun flag(name: String) = (read?.get(name) as? JsonPrimitive)?.booleanOrNull == true
                    done.resume(PageUse(flag("active"), flag("frame"), flag("text")))
                }
            }
        } ?: PageUse()

        // WebView's codes for a path through the proxy that didn't connect: -11 for a tunnel the
        // proxy refused or couldn't open (502, 503, 504), -8 for one held past 10 s, -5 for the
        // proxy itself gone, and the plain connection failures.
        private val retryableThroughNode = setOf(
            WebViewClient.ERROR_FAILED_SSL_HANDSHAKE, WebViewClient.ERROR_TIMEOUT, WebViewClient.ERROR_PROXY_AUTHENTICATION,
            WebViewClient.ERROR_CONNECT, WebViewClient.ERROR_HOST_LOOKUP, WebViewClient.ERROR_IO,
        )
    }
}

/**
 * The page's own navigations, capped as Chromium caps them (its NavigationRateLimiter): past
 * [LIMIT], each is refused until [window] has gone by since the count began, and then the count
 * starts over. Chromium leaves `location.reload()` out, and a page that reloaded itself without end
 * (a sign-in redirect between two paths, say) kept Ovenlight's main thread too busy to open its
 * menu.
 */
class PageNavigations(private val clock: TimeSource = TimeSource.Monotonic) {
    /** Every navigation counted since the count began, refused ones too. */
    var count = 0
        private set
    private var since = clock.markNow()

    /** Counts a navigation; false when it's refused. */
    fun next(): Boolean {
        count += 1
        if (count <= LIMIT) return true
        if (since.elapsedNow() <= window) return false
        since = clock.markNow()
        count = 1
        return true
    }

    companion object {
        const val LIMIT = 200
        val window = 10.seconds
    }
}

/**
 * A page's word that a download failed: the newest failure, one toast at a time, as the iPhone's
 * notice shows. A page that keeps its downloads full raises no stream of toasts to show on after
 * the person leaves, and a real failure among its refusals is still told.
 */
internal class DownloadNotice(private val context: Context) {
    private var shown: Toast? = null

    fun say(name: String?, full: Boolean) {
        val text = if (name == null) {
            context.getString(if (full) R.string.download_failed_file_space else R.string.download_failed_file)
        } else {
            context.getString(if (full) R.string.download_failed_space else R.string.download_failed, name)
        }
        shown?.cancel()
        shown = Toast.makeText(context, text, Toast.LENGTH_LONG).apply { show() }
    }
}
