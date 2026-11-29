package com.snowyghost.ovenlight

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.snowyghost.ovenlight.MediaCapturePolicy.MediaCaptureType
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Where an app's page meets the rest of the phone (the navigation and UI-delegate halves of
 * iOS's WebCoordinator): links that leave the app, other apps, a POST to another site, the
 * page's alert, confirm and prompt, its file input, fullscreen video and geolocation. Nothing
 * leaves while the page is off screen or Ovenlight is locked, since a page's script can fake a
 * tap and its dialog would show under the app's name over something else. Main thread only,
 * apart from [mainFrameRequested].
 */
class PageEdges(
    private val app: WebApp,
    private val view: WebView,
    /** The page's context, whose base is the activity while the page is on screen. */
    private val context: Context,
    private val scope: CoroutineScope,
    private val isLocked: StateFlow<Boolean>,
    private val lifecycle: AppLifecycle,
    /** Answers the page's camera and microphone requests (PageCapture). */
    private val capture: PageCapture,
    private val isShown: () -> Boolean,
    /** One of Ovenlight's own dialogs, sheets or menus is over the page ([OvenlightCovers], [mayRaise]). */
    private val covered: () -> Boolean,
    /** Loads the app's start page again, through the same checks as its first load. */
    private val home: () -> Unit,
    /** Stops the page's downloads under way and drops its waiting files, as the person stops the page ([quietDialogs]). */
    private val stopDownloads: () -> Unit,
    /** Tailscale's pages and every network's control server (NodeManager.controlHosts): a page never sends the person to them. */
    private val controlHosts: () -> Set<String>,
    /** The page is a starter copy, whose invite is still being claimed ([NavigationPolicy.decide]); a Keep Warm copy of a live app is not. */
    private val inStarter: () -> Boolean,
    /** Where the person's stop is kept, so the page's replacement keeps it too ([RendererEnds]). */
    private val stop: RendererEnds.Rule = RendererEnds.Rule(),
) {
    /** A dialog the page or Ovenlight shows over the page, one at a time. */
    sealed class Dialog {
        /** Taken away unanswered: answers with its fallback, unless it was answered. */
        abstract fun dropped()

        /**
         * A page's alert, confirm or prompt; past a few in a row it offers to stop them ([quietDialogs]).
         * [otherHost] names the frame of another site that raised it (see [NavigationPolicy.otherHost]).
         */
        sealed class FromPage(val message: String, val offersQuiet: Boolean, val otherHost: String? = null) : Dialog()

        class Alert(message: String, offersQuiet: Boolean, val answer: DialogAnswer<Unit>, otherHost: String? = null) : FromPage(message, offersQuiet, otherHost) {
            override fun dropped() = answer.dropped()
        }

        class Confirm(message: String, offersQuiet: Boolean, val answer: DialogAnswer<Boolean>, otherHost: String? = null) : FromPage(message, offersQuiet, otherHost) {
            override fun dropped() = answer.dropped()
        }

        class Prompt(message: String, offersQuiet: Boolean, val defaultText: String, val answer: DialogAnswer<String?>, otherHost: String? = null) : FromPage(message, offersQuiet, otherHost) {
            override fun dropped() = answer.dropped()
        }

        /** "Open in another app?" for a trip to another site that wasn't the person's, or past a few in a row ([trip]), [theirs] as the trip was. */
        class OpenSite(val url: URI, val theirs: Boolean) : FromPage(NavigationPolicy.target(url), offersQuiet = true) {
            override fun dropped() = Unit
        }

        /** An image input's sheet: take a photo, choose one, or choose a file when [files]. */
        class ChooseSource(val files: Boolean, val answer: DialogAnswer<Source?>) : Dialog() {
            override fun dropped() = answer.dropped()
        }

        /**
         * "Open in another app?", naming the link as [NavigationPolicy.target] cuts it, and the
         * [app] an intent: link opens by name (see [openedApp]), which the cut link may not show.
         */
        class OpenElsewhere(target: String, val intent: Intent, val app: String? = null, offersQuiet: Boolean) : FromPage(target, offersQuiet) {
            override fun dropped() = Unit
        }
    }

    private val mutableDialog = MutableStateFlow<Dialog?>(null)
    val dialog: StateFlow<Dialog?> = mutableDialog

    /** A video the page put in full screen, drawn above the app until Back or the page ends it. */
    class Fullscreen(val view: View, val callback: WebChromeClient.CustomViewCallback)

    private val mutableFullscreen = MutableStateFlow<Fullscreen?>(null)
    val fullscreen: StateFlow<Fullscreen?> = mutableFullscreen

    val chrome: WebChromeClient = Chrome()

    /**
     * The person can see the page: on screen, unlocked, and Ovenlight visible, in front or
     * paused under another app's dialog. Only then does its renderer's end count ([RendererEnds]).
     */
    val visible: Boolean
        get() = isShown() && !isLocked.value && context.componentActivity()?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true

    /**
     * The page is [visible] and Ovenlight is in front. Its script keeps running while Ovenlight
     * is away (in a picker, its own Custom Tab or another app), and the lock settles only on the
     * return.
     */
    val mayAct: Boolean
        get() = visible && context.componentActivity()?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true

    /**
     * What the page itself starts (a dialog, a tab, another app, a file pick, full screen) needs
     * [mayAct] and nothing of Ovenlight's own over the page, such as the invite composer, the
     * feedback sheet, a menu or the node's screen: a prompt or a tab raised over one could pass
     * for Ovenlight's. The page's own dialogs, sheets and capture question don't count, so a page
     * can ask again once the person has answered. The person's answers to the page's questions ([open], [start])
     * check [mayAct] alone.
     */
    val mayRaise: Boolean
        get() = mayAct && !covered()

    /**
     * A download may start: the page may raise ([mayRaise]: on screen, Ovenlight unlocked and in
     * front, nothing of Ovenlight's own over the page), and the person hasn't stopped the page
     * ([quiet]). The page's own download sheet doesn't count, so the files after the first one
     * still come.
     */
    val mayDownload: Boolean
        get() = mayRaise && !quiet

    // Navigation

    /** The page's client's shouldOverrideUrlLoading: true stops the navigation. */
    fun shouldOverrideUrlLoading(request: WebResourceRequest): Boolean {
        val tapped = request.hasGesture() && personActed()
        val chainWasTheirs = chainIsTheirs()
        if (request.isForMainFrame) {
            val address = AppPage.withoutFragment(request.url.toString())
            // A redirect within the app carries its chain on.
            chain = if (!request.isRedirect) (address to SystemClock.elapsedRealtime()).takeIf { tapped } else chain?.takeIf { chainWasTheirs }?.copy(first = address)
        }
        val url = NavigationPolicy.pageURI(request.url.toString()) ?: return true
        return when (val decision = decide(url, request.isForMainFrame, request.hasGesture())) {
            NavigationPolicy.Decision.Allow -> false
            NavigationPolicy.Decision.Refuse -> {
                OvenlightLog.i("${app.host}: refused a ${url.scheme ?: "schemeless"} link")
                true
            }
            is NavigationPolicy.Decision.OpenExternally -> {
                // WebView may name a redirect stopped here to the page's callbacks too ([skipped]).
                stopped = decision.url to SystemClock.elapsedRealtime()
                // A redirect carries no gesture even after a tap, so its trip is the person's as the request that started its chain was.
                openExternally(decision.url, theirs = if (request.isRedirect) chainWasTheirs else tapped)
                true
            }
        }
    }

    /** The policy's decision on an address for this page. */
    private fun decide(url: URI, isMainFrame: Boolean, tapped: Boolean): NavigationPolicy.Decision =
        NavigationPolicy.decide(url, app.startURL, isMainFrame, tapped, controlHosts(), inStarter())

    /**
     * The person's own act, as a trip needs alongside Chromium's gesture: a tap or key on the page
     * within its window ([PageWebView.tapped]), or any press with an accessibility service on,
     * whose clicks reach the page with no touch. A form's POST takes the tap or key alone
     * ([mainFrameRequested]).
     */
    private fun personActed(): Boolean =
        (view as? PageWebView)?.tapped() == true || context.getSystemService(AccessibilityManager::class.java)?.isEnabled == true

    /**
     * The address of the main-frame request that started the chain WebView is on, and when, if
     * it was the person's: a tapped link's (shouldOverrideUrlLoading) or a form's POST after a
     * tap ([mainFrameRequested]); null when it wasn't. A redirect out of the app, and the answer to a
     * POST, are the person's only within its window ([chainIsTheirs]), so a page's own move to
     * its own address that redirects outside asks as its move straight there does.
     */
    @Volatile private var chain: Pair<String, Long>? = null

    private fun chainIsTheirs(): Boolean = chain?.let { SystemClock.elapsedRealtime() - it.second < AppPage.TOUCH_WINDOW_MILLIS } == true

    /**
     * The page's client's shouldInterceptRequest for a main-frame request, off the main thread.
     * A form's POST, which shouldOverrideUrlLoading never sees, starts a chain here as a link
     * does, with no stand-in: the person's when it carries Chromium's gesture (a submit within a
     * few seconds of a real tap or key, a script's too) and the page was tapped or keyed within
     * the window. A GET for another address, such as a step back or a reload that
     * shouldOverrideUrlLoading isn't offered, ends the chain.
     */
    fun mainFrameRequested(request: WebResourceRequest) {
        if (request.isRedirect) return
        val address = AppPage.withoutFragment(request.url.toString())
        if (request.method == "GET") {
            if (chain?.first != address) chain = null
            return
        }
        chain = (address to SystemClock.elapsedRealtime()).takeIf { request.hasGesture() && (view as? PageWebView)?.tapped() == true }
    }

    /** A main-frame address as the policy judges one the page went to by itself; one that can't be read is refused. */
    private fun judge(url: String): NavigationPolicy.Decision =
        NavigationPolicy.pageURI(url)?.let { decide(it, isMainFrame = true, tapped = false) } ?: NavigationPolicy.Decision.Refuse

    /** What the view shows (not what a callback names) is an app's own page. */
    private fun showsAppPage(): Boolean = view.url?.let(::judge) == NavigationPolicy.Decision.Allow

    /**
     * The page's client's onPageStarted, which comes as a new main-frame document commits, never
     * for a navigation that leaves the document in place (a 204, an attachment, a route change).
     */
    fun pageStarted(url: String?) = skipped(url)

    /** The page's client's onPageFinished, which comes once one has committed, error pages included. */
    fun pageFinished(url: String?) {
        skipped(url)
        val back = returning ?: return
        // The way back's own page, which a callback names only once it has finished.
        if (url == null || judge(url) != NavigationPolicy.Decision.Allow || !showsAppPage()) return
        returning = null
        // Back never returns to the page that was stopped.
        if (back.home) view.clearHistory()
    }

    /**
     * The address a stopped navigation went to outside, and when: one navigation reaches here
     * from shouldOverrideUrlLoading and more than one callback, and is decided once.
     */
    private var stopped: Pair<URI, Long>? = null

    /** The view is on its way back to the app's page from [target], by a step back or by loading it again ([home]). */
    private class Return(val target: String, val home: Boolean, val at: Long)

    private var returning: Return? = null
    private var returnCheck: Job? = null

    /** When each recent way back began, so a page that keeps going elsewhere ends on a blank page, not in a loop. */
    private val returns = ArrayDeque<Long>()

    /**
     * shouldOverrideUrlLoading never sees a POST, nor a page's own move to a blob: URL, so a
     * POST to another site, or a blob of another origin, gets this far, its request already
     * gone. Its page comes here as it commits ([pageStarted]) and again once it has finished
     * ([pageFinished]), and what the view shows comes again at the end of a way back's window.
     * Each time, the view stops and goes back if it shows that page by then, and the address
     * goes once, as one of the page's own trips to another site ([trip]), as iOS does.
     */
    private fun skipped(url: String?) {
        url ?: return
        val decision = judge(url)
        // An app page committed, so the chain ended there: a reload or a step back starts none.
        if (decision == NavigationPolicy.Decision.Allow) {
            chain = null
            return
        }
        val now = SystemClock.elapsedRealtime()
        // While the way back loads, WebView may still name the stopped address, and stopping
        // then would stop the way back. The end of that window checks again.
        val back = returning
        if (back != null && back.target == url && now - back.at < RETURN_MILLIS) return
        OvenlightLog.i("${app.host}: stopped a page that skipped the navigation policy")
        view.stopLoading()
        if (!showsAppPage()) goBack(url, now)
        val last = stopped
        if (decision is NavigationPolicy.Decision.OpenExternally && (last == null || last.first != decision.url || now - last.second > RETURN_MILLIS)) {
            stopped = decision.url to now
            // The POST's own request, or the one whose redirect this is, decides ([chain]).
            trip(decision.url, theirs = chainIsTheirs())
        }
    }

    private fun goBack(target: String, now: Long) {
        returns.addLast(now)
        while (now - returns.first() > LOOP_MILLIS) returns.removeFirst()
        returnCheck?.cancel()
        if (returns.size > MAX_RETURNS) {
            OvenlightLog.i("${app.host}: the page keeps leaving the app; leaving it blank")
            returning = null
            view.loadUrl("about:blank")
            return
        }
        // By index, not goBack, which skips pages the person never touched (Chromium's history
        // intervention), as a script's POST leaves the one before it. Where WebView won't step
        // back at all, the app starts again from its own page.
        val step = view.canGoBackOrForward(-1)
        returning = Return(target, home = !step, at = now)
        if (step) view.goBackOrForward(-1) else home()
        returnCheck = scope.launch {
            delay(RETURN_MILLIS)
            returning = null
            view.url?.let(::skipped)
        }
    }

    /** Web pages open in a Custom Tab, an excursion, as a [trip] ([theirs] as it was); the dialer opens at once, unless the run asks first ([nextInRun]); every other app is asked about first. */
    fun openExternally(url: URI, theirs: Boolean) {
        if (!mayRaise) return
        val scheme = url.scheme?.lowercase()
        if (url.toString().length > NavigationPolicy.maxHandOffLength) {
            OvenlightLog.i("${app.host}: refused a $scheme link too long to hand on")
            return
        }
        if (scheme == "http" || scheme == "https") return trip(url, theirs)
        // An intent: link to a web page is that page, through the checks a plain link to it gets.
        val page = if (scheme == "intent") pageIn(url.toString()) else null
        if (page != null) {
            if (decide(page, isMainFrame = true, tapped = true) is NavigationPolicy.Decision.OpenExternally) {
                trip(page, theirs)
            } else {
                OvenlightLog.i("${app.host}: refused an intent link to a web page")
            }
            return
        }
        val intent = handOff(url) ?: run {
            OvenlightLog.i("${app.host}: refused a $scheme link to another app")
            return
        }
        // Counted with the page's dialogs: once it has a tap, a script can click such a link without end.
        if (quiet) return OvenlightLog.i("${app.host}: refused a $scheme link from a stopped page")
        val offersQuiet = nextInRun()
        if (!NavigationPolicy.asksBeforeOpening(url) && !offersQuiet) {
            start(intent)
            return closedInRun()
        }
        val pm = context.packageManager
        val app = openedApp(intent) { name ->
            systemCall("look up a link's app name", null) {
                pm.queryIntentActivities(intent, 0).firstOrNull { it.activityInfo.packageName == name }?.loadLabel(pm)?.toString()
            }
        }
        show(Dialog.OpenElsewhere(NavigationPolicy.target(url), intent, app, offersQuiet))
    }

    /** A web page in a Custom Tab, an excursion, or in Claude's app ([openInClaude]); true when it opened. */
    private fun openSite(url: URI, theirs: Boolean): Boolean =
        openInClaude(url, theirs) || CustomTabs.open(context, if (NavigationPolicy.isOvenlightLink(url)) NavigationPolicy.joinPage(url) else url, lifecycle) != CustomTabs.Opened.Failed

    /**
     * Fix with Claude's composer or a box's Add to Claude ([NavigationPolicy.opensInClaude]) straight to Claude's app, in
     * a task of its own, as other apps open, on the person's fresh touch on top ([handsToClaude]).
     * Otherwise, or when the start fails (no app, or a SecurityException), it's false, and the tab
     * opens as for any site. An explicit package needs no `<queries>` entry.
     */
    private fun openInClaude(url: URI, theirs: Boolean): Boolean = NavigationPolicy.opensInClaude(url, app.host) &&
        handsToClaude(theirs, mayRaise, (view as? PageWebView)?.lastTap, SystemClock.elapsedRealtime()) &&
        context.startOrFalse(
            Intent(Intent.ACTION_VIEW, url.toString().toUri()).setPackage(CLAUDE_PACKAGE).addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )

    /** A trip's tab is open: the person's return from it closes the trip ([inFront]). */
    private var onTrip = false

    /**
     * A trip to another site, such as a sign-in's redirect or a POST ([skipped]): one at a time,
     * none while a dialog shows or the last trip's tab is open. It opens at once only when it's
     * [theirs]: a link with Chromium's gesture and the person's act ([personActed]), or a redirect
     * or a POST's answer in a chain the person started ([chain]); Claude's links follow the same
     * rule on the tap itself ([handsToClaude]). Otherwise it asks first, naming the address, since a site
     * in the tab can send the person on to another app unasked. Each counts in the run with the page's dialogs,
     * since a script can click a link on each touch, so a page that sends the person off again as
     * each tab closes is asked about from the fourth, with the way out.
     */
    private fun trip(url: URI, theirs: Boolean) {
        if (quiet || onTrip || mutableDialog.value != null) return OvenlightLog.i("${app.host}: refused a trip to another site")
        // Off screen, locked or away nothing opens, nor what's too long to hand on, as openExternally logs.
        if (!mayRaise || url.toString().length > NavigationPolicy.maxHandOffLength) return openExternally(url, theirs)
        if (nextInRun() || !theirs) return show(Dialog.OpenSite(url, theirs))
        onTrip = openSite(url, theirs)
    }

    /** The intent that hands [url] to another app, or null when it would reach Ovenlight itself. */
    private fun handOff(url: URI): Intent? {
        val intent = when (url.scheme?.lowercase()) {
            "tel" -> Intent(Intent.ACTION_DIAL, url.toString().toUri())
            in NavigationPolicy.composes -> Intent(Intent.ACTION_SENDTO, url.toString().toUri())
            "intent" -> pageIntent(url.toString(), context.packageName) ?: return null
            else -> Intent(Intent.ACTION_VIEW, url.toString().toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
        }
        // Unanswerable counts as Ovenlight's own: refused.
        val own = systemCall("look up a link's app", true) {
            context.packageManager.queryIntentActivities(intent, 0).any { it.activityInfo.packageName == context.packageName }
        }
        return if (own) null else intent
    }

    /**
     * Another app opens only from the page on screen, unlocked; it takes the person out of
     * Ovenlight, in a task of its own, never under Ovenlight's card, where Recents would bring
     * it back without the unlock.
     */
    private fun start(intent: Intent) {
        if (!mayAct) return
        context.startOrFalse(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // Dialogs

    /** Not over the capture question, whose Allow a page's double tap would otherwise reach once the page's dialog closed. */
    private fun show(dialog: Dialog) {
        if (!mayRaise || capture.prompt.value != null) return dialog.dropped()
        mutableDialog.value?.dropped()
        mutableDialog.value = dialog
    }

    /**
     * The page's dialogs, capture questions, download sheets and own trips to other sites in a
     * row, each within [DIALOG_RUN_GAP_MILLIS] of the last one closing.
     */
    private var dialogRun = 0
    private var lastDialogClosed: Long? = null

    /**
     * The person stopped this page: each of its dialogs is answered with its fallback at once,
     * its camera and microphone are refused, and none of its downloads ([PageDownloads]) or its
     * own trips to other sites starts, until they reload the app or open it again
     * ([allowDialogsAgain]). Nothing the page does itself (a reload of its own, or the end of its
     * renderer) lifts it.
     */
    val quiet: Boolean get() = stop.dialogsStopped

    /**
     * Counts a page's dialog, a capture question, a download sheet or a trip in the run: true
     * past [DIALOG_LOOP_COUNT] in a row, however long each was read, when it offers "Don't let
     * this app show more dialogs", as Chrome does, so a page that asks in a loop can't trap the
     * person.
     */
    fun nextInRun(): Boolean {
        val now = SystemClock.elapsedRealtime()
        val closed = lastDialogClosed
        dialogRun = if (closed != null && now - closed < DIALOG_RUN_GAP_MILLIS) dialogRun + 1 else 1
        return dialogRun > DIALOG_LOOP_COUNT
    }

    /** A page's dialog, a capture question, a download sheet or a trip closed. */
    fun closedInRun() {
        lastDialogClosed = SystemClock.elapsedRealtime()
    }

    /** The frame of another site that raised a dialog, which WebView names by its address, as the camera question names it. */
    private fun askedBy(url: String?): String? = NavigationPolicy.otherHost(url?.let(NavigationPolicy::pageURI), app.startURL)

    /** A page's alert, confirm or prompt. */
    private fun fromPage(make: (offersQuiet: Boolean) -> Dialog.FromPage) {
        val dialog = make(nextInRun())
        if (quiet) return dialog.dropped()
        show(dialog)
    }

    fun quietDialogs() {
        stop.dialogsStopped = true
        stopDownloads()
    }

    /** The app opened again from the launcher: its page may show dialogs and download again. Try Again and Reload lift the stop through [RendererEnds.startOver]. */
    fun allowDialogsAgain() {
        stop.dialogsStopped = false
    }

    /** The dialog closed: answered, dismissed or let go, it answers once. */
    fun dismiss(dialog: Dialog) {
        if (dialog is Dialog.FromPage) closedInRun()
        if (mutableDialog.value === dialog) mutableDialog.value = null
        dialog.dropped()
    }

    /** "Open" in "Open in another app?". */
    fun open(dialog: Dialog.OpenElsewhere) {
        dismiss(dialog)
        start(dialog.intent)
    }

    fun open(dialog: Dialog.OpenSite) {
        dismiss(dialog)
        // Its Open is a tap on Ovenlight's dialog, not the page: the trip's own rule and the page's tap decide ([openInClaude]).
        if (mayAct) onTrip = openSite(dialog.url, dialog.theirs)
    }

    /** The page went: as [takenAway], and no way back is checked any more. */
    fun destroy() {
        returnCheck?.cancel()
        takenAway()
    }

    /**
     * The page left the screen (closed, covered, locked) or went: what it raised that stays up
     * over it, of all that [mayRaise] guards, is answered with its fallback or ends. That's its
     * dialog, its capture question (with the notice of a refusal) and its full screen. Tabs, other
     * apps and file picks leave Ovenlight instead, a download's sheet is Ovenlight's own, and a
     * file pick under way stays.
     */
    fun takenAway() {
        mutableDialog.value?.let(::dismiss)
        capture.takenAway()
        exitFullscreen()
    }

    /** A full screen the page asked for while it couldn't act, ended once it's in front again. */
    private var refusedFullscreen: WebChromeClient.CustomViewCallback? = null

    /** The page is on screen, unlocked and in front again: a full screen refused meanwhile ends now, and a trip's tab has closed. */
    fun inFront() {
        refusedFullscreen?.onCustomViewHidden()
        refusedFullscreen = null
        if (onTrip) closedInRun()
        onTrip = false
    }

    fun exitFullscreen() {
        val screen = mutableFullscreen.value ?: return
        mutableFullscreen.value = null
        screen.callback.onCustomViewHidden()
    }

    // The file input

    /**
     * The photo picker for images and video, documents otherwise, and the camera when the
     * input asks for capture. Each is an excursion, and its result reaches the page once
     * Ovenlight is in front and unlocked. The page's callback is answered exactly once.
     */
    private fun chooseFiles(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams) {
        val answer = DialogAnswer<Array<Uri>?>(null) { callback.onReceiveValue(it) }
        val activity = context.componentActivity()
        if (!mayRaise || activity == null) return answer.dropped()
        val multiple = params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        val mime = { ext: String -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) }
        when (val kind = FileChoice.kind(params.acceptTypes?.toList().orEmpty(), params.isCaptureEnabled, mime, filesForMedia = Build.VERSION.SDK_INT < 30)) {
            is FileChoice.Kind.Camera -> capture(activity, kind.video, answer)
            is FileChoice.Kind.Media -> photos(activity, kind, multiple, answer)
            is FileChoice.Kind.Documents -> documents(activity, kind, multiple, answer)
            is FileChoice.Kind.Choice -> show(
                Dialog.ChooseSource(files = kind.documents != null, DialogAnswer<Source?>(null) { source ->
                    when (source) {
                        null -> answer.dropped()
                        Source.Camera -> capture(activity, video = false, answer)
                        Source.Photos -> photos(activity, kind.media, multiple, answer)
                        Source.Files -> kind.documents?.let { documents(activity, it, multiple, answer) } ?: answer.dropped()
                    }
                }),
            )
        }
    }

    /** Where an image input's file comes from, in Ovenlight's sheet. */
    enum class Source { Camera, Photos, Files }

    private fun photos(activity: ComponentActivity, media: FileChoice.Kind.Media, multiple: Boolean, answer: DialogAnswer<Array<Uri>?>) {
        val type = when {
            media.single != null -> ActivityResultContracts.PickVisualMedia.SingleMimeType(media.single)
            media.images && media.videos -> ActivityResultContracts.PickVisualMedia.ImageAndVideo
            media.videos -> ActivityResultContracts.PickVisualMedia.VideoOnly
            else -> ActivityResultContracts.PickVisualMedia.ImageOnly
        }
        val request = PickVisualMediaRequest.Builder().setMediaType(type).build()
        if (multiple) {
            pick(activity, ActivityResultContracts.PickMultipleVisualMedia(), request, answer) { activity.othersDocuments(it) }
        } else {
            pick(activity, ActivityResultContracts.PickVisualMedia(), request, answer) { activity.othersDocuments(listOfNotNull(it)) }
        }
    }

    private fun documents(activity: ComponentActivity, documents: FileChoice.Kind.Documents, multiple: Boolean, answer: DialogAnswer<Array<Uri>?>) {
        val types = documents.types.toTypedArray()
        if (multiple) {
            pick(activity, ActivityResultContracts.OpenMultipleDocuments(), types, answer) { activity.othersDocuments(it) }
        } else {
            pick(activity, ActivityResultContracts.OpenDocument(), types, answer) { activity.othersDocuments(listOfNotNull(it)) }
        }
    }

    /**
     * Ovenlight declares the camera permission (for pages and the invite scanner), so the
     * camera app takes a picture for it only once that is granted. The permission's own
     * prompt is drawn over Ovenlight and isn't an excursion. Turned off for good, the page gets
     * nothing and Ovenlight says where to allow it, as for a page's own camera.
     */
    private fun capture(activity: ComponentActivity, video: Boolean, answer: DialogAnswer<Array<Uri>?>) {
        val take = {
            val file = CaptureFileProvider.newFile(activity, if (video) "mp4" else "jpg")
            val uri = FileProvider.getUriForFile(activity, CaptureFileProvider.authority(activity), file)
            val contract = if (video) ActivityResultContracts.CaptureVideo() else ActivityResultContracts.TakePicture()
            pick(activity, contract, uri, answer) { taken -> if (taken && file.length() > 0) arrayOf(uri) else null.also { file.delete() } }
        }
        RuntimePermissions.request(activity, listOf(Manifest.permission.CAMERA), refusedForGood = { capture.refused.value = MediaCaptureType.Camera }) { granted ->
            // The person just answered Ovenlight's own question; the result can come before the resume.
            if (granted && !isLocked.value) take() else answer.dropped()
        }
    }

    private fun <I, O> pick(
        activity: ComponentActivity, contract: ActivityResultContract<I, O>, input: I,
        answer: DialogAnswer<Array<Uri>?>, files: (O) -> Array<Uri>?,
    ) {
        lifecycle.beginExcursion()
        activity.launchOnce(contract, input, failed = {
            lifecycle.excursionEnded()
            answer.dropped()
        }) { result ->
            lifecycle.excursionEnded()
            val picked = files(result) ?: return@launchOnce answer.dropped()
            scope.launch {
                afterReturnAndUnlock(activity, isLocked)
                withContext(Dispatchers.IO) { picked.forEach { ready(activity, it) } }
                answer(picked)
            }
        }
    }

    /**
     * Opens a picked file until it opens, for up to two seconds. Right after the photo picker
     * returns, the media provider can fail the first open of its URI (EFAULT, while it
     * prepares the picker's path), and WebView, which doesn't try again, then gives the page
     * no file at all.
     */
    private suspend fun ready(activity: ComponentActivity, uri: Uri) {
        repeat(10) {
            try {
                activity.contentResolver.openAssetFileDescriptor(uri, "r")?.close()
                return
            } catch (_: IOException) {
                delay(200)
            } catch (_: SecurityException) {
                return
            }
        }
    }

    private inner class Chrome : WebChromeClient() {
        // Unanswered, WebView writes every console message, with its page's address, to the
        // system log. Release builds answer it with nothing.
        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = !BuildConfig.DEBUG

        override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
            fromPage { quiet -> Dialog.Alert(cut(message), quiet, DialogAnswer(Unit) { result.confirm() }, askedBy(url)) }
            return true
        }

        override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
            fromPage { quiet -> Dialog.Confirm(cut(message), quiet, DialogAnswer(false) { if (it) result.confirm() else result.cancel() }, askedBy(url)) }
            return true
        }

        override fun onJsPrompt(view: WebView, url: String?, message: String?, defaultValue: String?, result: JsPromptResult): Boolean {
            fromPage { quiet ->
                Dialog.Prompt(cut(message), quiet, cut(defaultValue), DialogAnswer<String?>(null) { if (it != null) result.confirm(it) else result.cancel() }, askedBy(url))
            }
            return true
        }

        /** The page leaves at once, as in WKWebView, which shows no such question. */
        override fun onJsBeforeUnload(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
            result.confirm()
            return true
        }

        override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            chooseFiles(callback, params)
            return true
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            // Refused once the page is back in front ([inFront]), never before: Chromium drops an
            // end that comes before it has finished entering full screen (a tenth of a second or
            // so), and then neither this request nor any later one of the page's ever settles.
            if (!mayRaise) {
                refusedFullscreen?.onCustomViewHidden()
                refusedFullscreen = callback
                return
            }
            exitFullscreen()
            mutableFullscreen.value = Fullscreen(view, callback)
        }

        override fun onHideCustomView() {
            mutableFullscreen.value = null
            refusedFullscreen = null
        }

        /** Ovenlight never gives a page the phone's location, as on iOS (docs/building-apps.md). */
        override fun onPermissionRequest(request: PermissionRequest) {
            // A page the person stopped gets no question, nor Android's.
            if (quiet) return request.deny()
            capture.onPermissionRequest(request)
        }

        override fun onPermissionRequestCanceled(request: PermissionRequest) {
            capture.onPermissionRequestCanceled(request)
        }

        override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback?) {
            callback?.invoke(origin, false, false)
        }
    }

    companion object {
        /** A page's dialog text past this many characters is cut: a page can pass megabytes. */
        private const val MAX_DIALOG_TEXT = 4_000

        /** Chrome's rule: past three dialogs in a row, the page's dialogs can be stopped. */
        private const val DIALOG_LOOP_COUNT = 3

        /** Claude's Android app ([openInClaude]). */
        private const val CLAUDE_PACKAGE = "com.anthropic.claude"

        /** A page's dialog that comes this soon after the last one closed is the next in a row. */
        private const val DIALOG_RUN_GAP_MILLIS = 1_000L

        /** A page's text as its dialog shows it, cut at [MAX_DIALOG_TEXT] without splitting a character. */
        internal fun cut(text: String?): String {
            val value = text.orEmpty()
            if (value.length <= MAX_DIALOG_TEXT) return value
            val end = if (value[MAX_DIALOG_TEXT - 1].isHighSurrogate()) MAX_DIALOG_TEXT - 1 else MAX_DIALOG_TEXT
            return value.substring(0, end) + "\u2026"
        }

        /** How long the way back from a stopped page may take before a new one is stopped again. */
        private const val RETURN_MILLIS = 3_000L

        /** More ways back than this within [LOOP_MILLIS] and the page is left blank. */
        private const val MAX_RETURNS = 3
        private const val LOOP_MILLIS = 30_000L

        /**
         * The app an intent: link opens, by name for the dialog: its label ([label], given the
         * package), else the package. Null when the link names none and the system chooses.
         */
        fun openedApp(intent: Intent, label: (String) -> String?): String? =
            intent.`package`?.let { pkg -> label(pkg)?.takeIf { it.isNotBlank() } ?: pkg }

        /** The web page an `intent:` link names as its data, which opens as a plain link to it does. */
        private fun pageIn(text: String): URI? =
            runCatching { Intent.parseUri(text, Intent.URI_INTENT_SCHEME) }.getOrNull()?.dataString?.let(NavigationPolicy::pageURI)
                ?.takeIf { it.scheme?.lowercase() == "http" || it.scheme?.lowercase() == "https" }

        /**
         * An `intent:` link as another app may receive it, or null. Parsed without
         * URI_ALLOW_UNSAFE; only a view of something goes ahead; never one for Ovenlight's own
         * package, nor one carrying the phone's files, a web page or Ovenlight's own link. Its component
         * and selector go, so the system picks what handles it, as a browser does, and so do
         * its flags and every extra that names an address (`S.browser_fallback_url` among
         * them, which is never followed).
         */
        fun pageIntent(text: String, ownPackage: String): Intent? {
            // A malformed link throws URISyntaxException, or a number format error for a bad extra.
            val intent = runCatching { Intent.parseUri(text, Intent.URI_INTENT_SCHEME) }.getOrNull() ?: return null
            if (intent.action != Intent.ACTION_VIEW || intent.`package`.equals(ownPackage, ignoreCase = true)) return null
            val data = intent.data?.let { uri(it.toString()) ?: return null }
            if (!NavigationPolicy.mayCarry(data)) return null
            intent.component = null
            intent.selector = null
            intent.flags = 0
            intent.clipData = null
            intent.removeExtra("browser_fallback_url")
            intent.extras?.let { extras ->
                for (key in extras.keySet().toList()) {
                    @Suppress("DEPRECATION") // The extras an intent: link can carry are plain values.
                    val value = extras.get(key)
                    if (value is CharSequence && NavigationPolicy.carriesURI(value.toString())) intent.removeExtra(key)
                }
            }
            intent.addCategory(Intent.CATEGORY_BROWSABLE)
            return intent
        }
    }
}

/**
 * Waits for Ovenlight's return from a picker, which may lock first as it starts again, then for
 * the unlock, even when the activity that opened the picker went meanwhile: a picked or saved
 * file never moves while Ovenlight is locked.
 */
internal suspend fun afterReturnAndUnlock(activity: ComponentActivity, isLocked: StateFlow<Boolean>) {
    activity.lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) || it == Lifecycle.State.DESTROYED }
    isLocked.first { !it }
}

/**
 * Whether a picker's answer is a document another app serves: a content URI on an authority
 * Ovenlight's package doesn't hold. A file URI, or one of Ovenlight's own providers, would have
 * Ovenlight read or write its own files. A user id before the authority (`0@`) still opens that
 * authority's provider, so it's the authority after it that counts. The camera's answer is
 * Ovenlight's own URI, which it made itself, and doesn't come through here.
 */
internal fun Context.isAnotherAppsDocument(uri: Uri): Boolean {
    val authority = uri.authority?.substringAfterLast('@') ?: return false
    return uri.scheme == ContentResolver.SCHEME_CONTENT && packageManager.resolveContentProvider(authority, 0)?.packageName != packageName
}

/** What the page may have from a picker's answer: all of it when each is another app's document ([isAnotherAppsDocument]), else nothing. */
private fun Context.othersDocuments(uris: List<Uri>): Array<Uri>? =
    uris.takeIf { it.isNotEmpty() && it.all { uri -> isAnotherAppsDocument(uri) } }?.toTypedArray()

/**
 * Launches [contract] once, on the activity's own registry without a lifecycle, so the result
 * arrives even while the lock is up or the asking screen has gone, and unregisters once it has.
 * An activity made again meanwhile never gets the result, so its end calls [failed], as does a
 * contract nothing on the phone handles.
 */
internal fun <I, O> ComponentActivity.launchOnce(contract: ActivityResultContract<I, O>, input: I, failed: () -> Unit, done: (O) -> Unit) {
    var launcher: ActivityResultLauncher<I>? = null
    var ended: LifecycleEventObserver? = null
    val finish = {
        launcher?.unregister()
        ended?.let(lifecycle::removeObserver)
    }
    launcher = activityResultRegistry.register("ovenlight-${UUID.randomUUID()}", contract) { result ->
        finish()
        done(result)
    }
    ended = LifecycleEventObserver { _, event ->
        if (event != Lifecycle.Event.ON_DESTROY) return@LifecycleEventObserver
        finish()
        failed()
    }
    lifecycle.addObserver(ended)
    try {
        launcher.launch(input)
    } catch (_: ActivityNotFoundException) {
        finish()
        failed()
    }
}

/** Which picker a page's file input opens, from its `accept` and `capture`. */
object FileChoice {
    sealed class Kind {
        data class Camera(val video: Boolean) : Kind()

        /** The photo picker: [single] when the input names exactly one type. */
        data class Media(val images: Boolean, val videos: Boolean, val single: String?) : Kind()
        data class Documents(val types: List<String>) : Kind()

        /**
         * An image input without `capture`: Ovenlight's sheet offers the camera and the photo
         * picker, as WebKit's menu does, and [documents] too when the input takes more than
         * photos and videos, or before Android 11 ([kind]).
         */
        data class Choice(val media: Media, val documents: Documents?) : Kind()
    }

    /**
     * [accept] is WebView's list (types, wildcards and `.ext` names); an empty one, or one with
     * a name [mimeType] doesn't know, takes any file. So does one longer than a page needs: the
     * types go to the picker in one binder transaction, which a page's 100,000 overflowed, a
     * crash on every tap. The camera goes only where a photo or
     * video would do. [filesForMedia] offers files for every photo or video input, beside the
     * photo picker for images and in its place for video: before Android 11 the photo picker is
     * Play services' backport, which the manifest doesn't ask Play to install (no
     * ModuleDependencies entry), so it may not be there, and files are the way in.
     */
    fun kind(accept: List<String>, capture: Boolean, mimeType: (String) -> String?, filesForMedia: Boolean = false): Kind {
        val tokens = accept.flatMap { it.split(',') }.map { it.trimmingWhitespace().lowercase() }.filter { it.isNotEmpty() }
            .takeIf { it.size <= 100 && it.all { token -> token.length <= 255 } }.orEmpty()
        val types = tokens.map { if (it.startsWith(".")) mimeType(it.drop(1)) else it }
        val any = types.isEmpty() || types.any { it == null || it == "*/*" }
        val known = types.filterNotNull()
        val visual = known.filter { it.startsWith("image/") || it.startsWith("video/") }
        val onlyMedia = !any && visual.size == known.size
        if (capture && (any || onlyMedia)) return Kind.Camera(video = onlyMedia && known.all { it.startsWith("video/") })
        val media = Kind.Media(
            images = visual.any { it.startsWith("image/") }, videos = visual.any { it.startsWith("video/") },
            single = visual.distinct().singleOrNull()?.takeUnless { it.endsWith("/*") },
        )
        val documents = Kind.Documents(if (any) listOf("*/*") else known.distinct())
        return when {
            media.images -> Kind.Choice(media, if (onlyMedia && !filesForMedia) null else documents)
            onlyMedia && !filesForMedia -> media
            else -> documents
        }
    }
}

/** Where the camera writes a photo or video for a page, in `cacheDir/Captures`. */
class CaptureFileProvider : FileProvider() {
    companion object {
        fun authority(context: Context) = "${context.packageName}.captures"

        private fun folder(context: Context) = File(context.cacheDir, "Captures")

        fun newFile(context: Context, extension: String): File =
            File.createTempFile("capture-", ".$extension", folder(context).apply { mkdirs() })

        /** Clears the last process's captures, which no page can still hold, as the download shelf does. */
        fun emptyAtLaunch(context: Context) {
            folder(context).listFiles()?.forEach(File::delete)
        }
    }
}

/**
 * Ovenlight's own dialogs, sheets and menus that are up, and the node's screen over a page, each
 * counted while it is composed ([CoversPage]). While one is up a page raises nothing
 * ([PageEdges.mayRaise]): what it raised would sit over Ovenlight's and could pass for it. The
 * page's own dialogs, sheets and capture question never count, nor do WebView's own popups.
 * Main thread only.
 */
object OvenlightCovers {
    internal var count = 0

    val up: Boolean get() = count > 0
}

/** Marks the dialog, sheet, menu or screen it is composed in as one of Ovenlight's own, over the page ([OvenlightCovers]). */
@Composable
fun CoversPage() {
    DisposableEffect(Unit) {
        OvenlightCovers.count += 1
        onDispose { OvenlightCovers.count -= 1 }
    }
}

/**
 * The page's dialogs and its fullscreen video, over the app. Goes last in the app's screen, so
 * full screen covers the chrome and its Back comes first. Leaving composition (the app
 * closing, the lock) answers any dialog and ends full screen.
 */
@Composable
fun PageEdgesLayer(edges: PageEdges, appName: String) {
    val dialog by edges.dialog.collectAsState()
    val fullscreen by edges.fullscreen.collectAsState()
    DisposableEffect(edges) { onDispose(edges::takenAway) }
    LifecycleResumeEffect(edges) {
        edges.inFront()
        onPauseOrDispose {}
    }
    fullscreen?.let { key(it) { FullscreenView(it, appName, edges::exitFullscreen) } }
    dialog?.let { key(it) { PageDialog(edges, it, appName) } }
}

/**
 * The page's full screen, with the system bars hidden. A page could draw anything there (a
 * fake lock or system screen), so for its first seconds a notice names the app and the way
 * out, as Chrome's does. Back exits, and so does a swipe that brings the bars back.
 */
@Composable
private fun FullscreenView(screen: PageEdges.Fullscreen, appName: String, exit: () -> Unit) {
    val window = LocalActivity.current?.window
    val currentExit by rememberUpdatedState(exit)
    DisposableEffect(window) {
        val decor = window?.decorView
        val bars = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        // Not transient: bars a swipe brings back stay, and that ends full screen.
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        // Read from the window itself, which knows whether the bars show however they came
        // back. Not systemBars(), whose caption bar never shows on a phone. Before Android 11
        // the insets keep the bars' size while they're hidden (edge to edge lays out stable),
        // so there the window's own flags say it.
        var barsWentAway = false
        val check = object : Runnable {
            override fun run() {
                val visible = if (Build.VERSION.SDK_INT < 30) {
                    @Suppress("DEPRECATION")
                    decor?.systemUiVisibility?.let { it and (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION) == 0 }
                } else {
                    decor?.let(ViewCompat::getRootWindowInsets)?.let {
                        it.isVisible(WindowInsetsCompat.Type.statusBars()) || it.isVisible(WindowInsetsCompat.Type.navigationBars())
                    }
                }
                if (visible == false) barsWentAway = true else if (visible == true && barsWentAway) return currentExit()
                decor?.postDelayed(this, BARS_CHECK_MILLIS)
            }
        }
        decor?.post(check)
        onDispose {
            decor?.removeCallbacks(check)
            bars?.show(WindowInsetsCompat.Type.systemBars())
        }
    }
    BackHandler(onBack = exit)
    var notice by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        delay(FULLSCREEN_NOTICE_MILLIS)
        notice = false
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { screen.view.also { (it.parent as? ViewGroup)?.removeView(it) } },
            modifier = Modifier.fillMaxSize(),
        )
        AnimatedVisibility(
            notice, Modifier.align(Alignment.TopCenter).displayCutoutPadding().padding(top = 24.dp, start = 16.dp, end = 16.dp),
            enter = fadeIn(), exit = fadeOut(),
        ) {
            Column(
                Modifier.background(Color.Black.copy(alpha = 0.8f), RoundedCornerShape(16.dp)).padding(horizontal = 20.dp, vertical = 12.dp)
                    .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(stringResource(R.string.page_fullscreen_notice, appName), color = Color.White, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center)
                Text(stringResource(R.string.page_fullscreen_exit), color = Color.White, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            }
        }
    }
}

/** How often full screen checks whether a swipe brought the bars back. */
private const val BARS_CHECK_MILLIS = 250L

/** How long full screen's notice shows, as Chrome's does. */
private const val FULLSCREEN_NOTICE_MILLIS = 4_000L

@Composable
private fun PageDialog(edges: PageEdges, dialog: PageEdges.Dialog, appName: String) {
    // Whatever takes it away answers it with its fallback, once.
    DisposableEffect(dialog) { onDispose(dialog::dropped) }
    // Closed any way the person closes it, a page's dialog stops the rest if they chose so.
    var stopMore by remember(dialog) { mutableStateOf(false) }
    val dismiss = {
        if (stopMore) edges.quietDialogs()
        edges.dismiss(dialog)
    }
    val asker = (dialog as? PageEdges.Dialog.FromPage)?.otherHost
    val title: @Composable () -> Unit = {
        Text(
            when {
                asker == null -> appName
                asker == NavigationPolicy.UNNAMED_FRAME -> stringResource(R.string.page_dialog_from_unnamed_frame, appName)
                else -> stringResource(R.string.page_dialog_from_frame, asker, appName)
            },
        )
    }
    val quiet: @Composable () -> Unit = { if ((dialog as? PageEdges.Dialog.FromPage)?.offersQuiet == true) QuietChoice(stopMore) { stopMore = it } }
    val guard = rememberOverlayGuard(dialog)
    val quietAndWhy: @Composable () -> Unit = {
        quiet()
        guard.Reason()
    }
    when (dialog) {
        is PageEdges.Dialog.Alert -> AlertDialog(
            onDismissRequest = dismiss, title = title, text = { DialogText(dialog.message, quiet) },
            confirmButton = { TextButton(onClick = { dialog.answer(Unit); dismiss() }) { Text(stringResource(R.string.ok)) } },
        )
        is PageEdges.Dialog.Confirm -> AlertDialog(
            onDismissRequest = dismiss, title = title, text = { DialogText(dialog.message, quiet) },
            confirmButton = { TextButton(onClick = { dialog.answer(true); dismiss() }) { Text(stringResource(R.string.ok)) } },
            dismissButton = { TextButton(onClick = { dialog.answer(false); dismiss() }) { Text(stringResource(R.string.cancel)) } },
        )
        is PageEdges.Dialog.Prompt -> {
            var text by rememberSaveable(dialog) { mutableStateOf(dialog.defaultText) }
            AlertDialog(
                onDismissRequest = dismiss, title = title,
                text = {
                    DialogText(dialog.message) {
                        OutlinedTextField(
                            value = text, onValueChange = { text = it }, singleLine = true,
                            label = { Text(stringResource(R.string.page_prompt_field)) },
                            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                        )
                        quiet()
                    }
                },
                confirmButton = { TextButton(onClick = { dialog.answer(text); dismiss() }) { Text(stringResource(R.string.ok)) } },
                dismissButton = { TextButton(onClick = { dialog.answer(null); dismiss() }) { Text(stringResource(R.string.cancel)) } },
            )
        }
        is PageEdges.Dialog.OpenSite -> AlertDialog(
            onDismissRequest = dismiss,
            title = { Text(stringResource(R.string.page_open_elsewhere_title)) },
            text = {
                GuardedFromOverlays()
                DialogText(stringResource(R.string.page_open_elsewhere_body, appName, dialog.message), quietAndWhy)
            },
            confirmButton = {
                GoAheadButton(dialog, stringResource(R.string.open), guard) {
                    if (stopMore) edges.quietDialogs()
                    edges.open(dialog)
                }
            },
            dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
        )
        is PageEdges.Dialog.ChooseSource -> SourceSheet(dialog, dismiss)
        is PageEdges.Dialog.OpenElsewhere -> AlertDialog(
            onDismissRequest = dismiss,
            title = { Text(stringResource(R.string.page_open_elsewhere_title)) },
            text = {
                GuardedFromOverlays()
                DialogText(
                    dialog.app?.let { stringResource(R.string.page_open_elsewhere_app_body, appName, dialog.message, it) }
                        ?: stringResource(R.string.page_open_elsewhere_body, appName, dialog.message),
                    quietAndWhy,
                )
            },
            confirmButton = {
                GoAheadButton(dialog, stringResource(R.string.open), guard) {
                    if (stopMore) edges.quietDialogs()
                    edges.open(dialog)
                }
            },
            dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** An image input's choice, as a small sheet over the page; a choice or a swipe away closes it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SourceSheet(dialog: PageEdges.Dialog.ChooseSource, dismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = dismiss, dragHandle = { SheetDragHandle() }) {
        val choose = { source: PageEdges.Source ->
            dialog.answer(source)
            dismiss()
        }
        SheetRow(R.drawable.ic_photo_camera, stringResource(R.string.page_take_photo)) { choose(PageEdges.Source.Camera) }
        SheetRow(R.drawable.ic_photo_library, stringResource(R.string.page_choose_photo)) { choose(PageEdges.Source.Photos) }
        if (dialog.files) SheetRow(R.drawable.ic_description, stringResource(R.string.page_choose_file)) { choose(PageEdges.Source.Files) }
        Spacer(Modifier.navigationBarsPadding().padding(bottom = 16.dp))
    }
}

/** How long Ovenlight's own prompts ("Open in another app?", the capture prompt) ignore their go-ahead after they show. */
internal const val PROMPT_DELAY_MILLIS = 500L

/**
 * Whether a go-ahead tapped at [nowMillis] counts: its window has focus, and [PROMPT_DELAY_MILLIS]
 * have passed since it showed or last took focus ([sinceMillis]).
 */
internal fun goAheadCounts(focused: Boolean, sinceMillis: Long, nowMillis: Long) = focused && nowMillis - sinceMillis >= PROMPT_DELAY_MILLIS

/**
 * Whether a link for Claude goes to Claude's app: the navigation was [tapped] (the person's,
 * as PageEdges.trip judges it), the person tapped or keyed the page ([PageWebView.lastTap],
 * elapsed realtime) under [AppPage.TOUCH_WINDOW_MILLIS] ago, with no stand-in, and the page is
 * [onTop] ([PageEdges.mayRaise]).
 */
internal fun handsToClaude(tapped: Boolean, onTop: Boolean, lastTap: Long?, now: Long): Boolean =
    tapped && onTop && lastTap != null && now - lastTap < AppPage.TOUCH_WINDOW_MILLIS

/**
 * The go-ahead of one of Ovenlight's own prompts, shown for [prompt]. Not at once: the page's
 * own "tap twice here" can't land its second tap on it, not even once an alert of the page's
 * that opened over the prompt closes, since the wait starts over as the prompt's window takes
 * focus back.
 */
@Composable
internal fun GoAheadButton(prompt: Any, label: String, guard: OverlayGuard, onClick: () -> Unit) {
    val counts = rememberGoAhead(prompt)
    UnobscuredButton(label, guard) { if (counts()) onClick() }
}

/** Whether a go-ahead for [prompt] counts as it's tapped ([goAheadCounts]), the wait starting as [prompt] shows or its window takes focus. */
@Composable
internal fun rememberGoAhead(prompt: Any): () -> Boolean {
    val focused = LocalWindowInfo.current.isWindowFocused
    val since = remember(prompt, focused) { SystemClock.uptimeMillis() }
    return { goAheadCounts(focused, since, SystemClock.uptimeMillis()) }
}

/**
 * A prompt's go-ahead, which below Android 12, where its window takes taps through another
 * app's overlay (see [GuardedFromOverlays]), drops such a tap, as Android's own permission
 * prompts did, and a tap while another app's window covers any part of the screen
 * ([OVERLAID]), which could hide the words above the button. [guard]'s [OverlayGuard.Reason],
 * in the same window, says why. Everything else on the screen still takes taps under a screen
 * dimmer.
 */
@Composable
internal fun UnobscuredButton(label: String, guard: OverlayGuard, onClick: () -> Unit) {
    TextButton(onClick = guard.tap(onClick), modifier = guard.modifier) { Text(label) }
}

/** A touch through another app's window, or with one over another part of the screen. */
private const val OVERLAID = MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED

/**
 * What [UnobscuredButton] does, for a button of another look: its [modifier] on the button, its
 * click through [tap], and its [Reason] in the same window. The reason is in no window of its
 * own, which would itself be over the screen and drop the person's next tap.
 */
internal class OverlayGuard {
    private var obscured = false

    /** A tap was dropped, and no tap has gone through since. */
    var dropped by mutableStateOf(false)
        private set

    val modifier = Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Press) {
                    obscured = Build.VERSION.SDK_INT < 31 && event.motionEvent?.let { it.flags and OVERLAID != 0 } == true
                }
            }
        }
    }

    fun tap(onClick: () -> Unit): () -> Unit = {
        dropped = obscured
        if (!obscured) onClick()
        // A press with no touch, from TalkBack say, counts.
        obscured = false
    }

    /** Why the last tap was dropped, while it stands, read out as it shows. */
    @Composable
    fun Reason(modifier: Modifier = Modifier) {
        if (!dropped) return
        Text(
            stringResource(R.string.page_obscured_tap),
            modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/** A guard for one question, [key], so a reason never carries over to the next. */
@Composable
internal fun rememberOverlayGuard(key: Any?): OverlayGuard = remember(key) { OverlayGuard() }

/** Chrome's way out of a page's dialog loop, on each dialog in its run ([PageEdges.nextInRun], [PageEdges.quietDialogs]). */
@Composable
internal fun QuietChoice(checked: Boolean, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) {
    Row(
        modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Text(stringResource(R.string.page_quiet_dialogs), Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * Ovenlight's own prompt can't be tapjacked: while it shows, its window (a dialog's, or else
 * the activity's) drops touches that pass through another app's overlay, and other apps'
 * overlays hide. Both end with it, so a window has one such prompt at a time. Only where Android
 * hides overlays (12 and up): below that the guard would drop every tap under a screen-dimming
 * app, as on the lock screen.
 */
@Composable
internal fun GuardedFromOverlays() {
    if (Build.VERSION.SDK_INT < 31) return
    val view = LocalView.current
    DisposableEffect(view) {
        val window = view.dialogWindow() ?: view.context.componentActivity()?.window
        window?.decorView?.filterTouchesWhenObscured = true
        window?.setHideOverlayWindows(true)
        onDispose {
            window?.decorView?.filterTouchesWhenObscured = false
            window?.setHideOverlayWindows(false)
        }
    }
}
