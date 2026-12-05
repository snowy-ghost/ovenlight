package com.snowyghost.ovenlight

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.MutableContextWrapper
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import java.net.URI
import java.text.BreakIterator
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Keeps a live web view per recently used app, so switching apps doesn't reload them. Each
 * view lives outside composition on a [MutableContextWrapper], its profile named by its app's
 * data store, and is attached to the screen only while its app is open. Main thread only.
 */
class WebViewPool(
    private val context: Context,
    private val nodes: NodeManager,
    private val scope: CoroutineScope,
    /** Ovenlight is locked: nothing downloads, captures or opens a page's dialogs. */
    val isLocked: StateFlow<Boolean>,
    /** Where pages count the copies they missed, for the next registration to take. */
    val misses: CopyMisses = CopyMisses(PreferencesStore(context)),
) {
    private val pages = mutableMapOf<UUID, AppPage>()
    private val recent = mutableListOf<UUID>()

    /** Apps whose dropped page showed its copy, with what the copy knew, so the next one opens it at once as it was. */
    private val showedCopy = mutableMapOf<UUID, AppPage.ShownCopy>()

    /** Each app's renderer ends, and whether the person stopped its dialogs ([RendererEnds]). */
    internal val rendererEnds = RendererEnds()

    /** Its pages with a download running, which keep the screen on. */
    val downloading = DownloadingPages()

    /** Goes up when a page is replaced, so its app's screen fetches the new one. */
    val revision = MutableStateFlow(0)

    /** Set once at launch (the guests need the pool's discards through the registry). */
    lateinit var guests: GuestManager

    /** Set once at launch: an app that gives up on its computer asks the mailbox for a copy. */
    var mailbox: MailboxRefresh? = null

    /** A tapped page's app node answered that it's another (AppModel.otherNode). */
    var otherNode: (WebApp) -> Unit = {}

    /** Waits out a change of the app's node under way (PushRegistration.afterNodeChange), before a page's first load. */
    var afterNodeChange: suspend (WebApp) -> Unit = {}

    /** The app on screen, unlocked; its page may download, capture and answer dialogs. */
    var onScreen: UUID? = null
        set(value) {
            if (field == value) return
            field?.let { pages[it]?.offScreen() }
            field = value
            value?.let { pages[it]?.onScreen() }
        }

    private val maxLive = maxLive(context)

    init {
        nodes.onLoggingOut = { node -> discard { it.node === node } }
        nodes.onOwnerSuffixChanged = ::discardStaleRoutes
    }

    /** The app's page, made now unless one through its current route is live. */
    fun page(app: WebApp): AppPage {
        pages[app.id]?.let { page ->
            // The app's route changed since its view was made (the owner's tailnet became
            // known, or another one), its renderer went, or Clear data gave it a new data store
            // while the person stayed: the view starts over through the right node, on its store.
            if (Routing.mayLoad(page.node, nodes.node(app)) && !page.rendererGone && page.app.dataStoreID == app.dataStoreID) {
                touch(app.id)
                // Its name now, after a rename while it lived.
                page.app = app
                return page
            }
            discard(app.id)
            // One whose renderer went hands on its copy, as replace does.
            page.copyWhenGone?.let { showedCopy[app.id] = it }
        }
        touch(app.id)
        val page = AppPage(app, nodes.node(app), this, nodes, scope, context, copyBefore = showedCopy.remove(app.id))
        pages[app.id] = page
        // A page whose renderer keeps ending stops at an error whose Try Again starts over.
        if (rendererEnds.exhausted(app.id)) page.failRenderer() else page.start()
        trim(keeping = maxLive)
        return page
    }

    /** Why a share went no further, until the person closes it. It outlasts the page that failed. */
    val shareFailure = MutableStateFlow<String?>(null)

    /** Opens [request] in [app]'s page, in a new one when this one can't take it (see [AppPage.canTakeShare]). */
    fun share(request: ShareRequest, app: WebApp) {
        // Its computer just answered, so no copy a page before this one handed on.
        showedCopy.remove(app.id)
        pages[app.id]?.let {
            if (!it.canTakeShare) {
                discard(app.id)
                revision.value += 1
            }
        }
        page(app).share(request)
    }

    /**
     * Ovenlight came back to the front: a page off screen whose copy is past its age goes
     * ([AppPage.dropIfAged]), and the page on screen looks for its computer, or checks it's still there.
     */
    fun cameToFront() {
        pages.values.filter { it.app.id != onScreen }.forEach { it.dropIfAged() }
        onScreen?.let { pages[it]?.appeared(cameToFront = true) }
    }

    /**
     * One of [routeKey]'s page's calls reached [host] or didn't. One that reached tells the page's
     * node that host answered ([MembershipNode.answered]), and calls to the app's own host go to
     * the page ([AppPage.called]).
     */
    fun called(routeKey: String, host: String, reached: Boolean) {
        val page = pages.values.firstOrNull { it.routeKey == routeKey } ?: return
        if (reached) page.node?.answered(host)
        if (host == Discovery.normalizedHost(page.app.host)) page.called(reached)
    }

    /** Whether the app has a live page; tests ask. */
    internal fun hasPage(id: UUID): Boolean = id in pages

    /** Ends every page's microphone and camera streams, on screen or not, so none runs under the lock. */
    fun stopCapture(): Unit = stopCapture(pages.values.map { it.capture })

    /** From now on, each time Ovenlight locks, every page's capture stops. */
    fun stopCaptureWhenLocked() = stopCaptureWhenLocked(scope, isLocked) { pages.values.map { it.capture } }

    /** Ovenlight left, maybe to end there: every page's cookies go to disk now (see [AppPage.flushCookies]). */
    fun flushCookies(): Unit = pages.values.forEach { it.flushCookies() }

    /**
     * Pages' timers pause while Ovenlight is away (AppLifecycle's leaving rules), never during an
     * excursion or for the lock. WebView's timers are process-wide, so one view does it for all.
     */
    var timersPaused = false
        set(value) {
            if (field == value) return
            field = value
            // Leaving also ends every download, said on the page's return, and every check that a
            // page's computer is still there: none runs on while the person is elsewhere.
            if (value) {
                pages.values.forEach {
                    it.downloads.left()
                    it.endLiveCheck()
                }
            }
            val view = pages.values.firstOrNull()?.view ?: return
            if (value) view.pauseTimers() else view.resumeTimers()
        }

    /**
     * Memory is short: pages off screen go, down to one. Android sends BACKGROUND once Ovenlight is
     * in the background; UI_HIDDEN also comes for an excursion, when pages must stay.
     */
    fun trimMemory(level: Int, away: Boolean) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND || (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN && away)) trim(keeping = 1)
    }

    /** The phone's font size changed: every live page's text follows it. */
    fun fontScaleChanged(fontScale: Float) = pages.values.forEach { WebViewSetup.followTextSize(it.view, fontScale) }

    /** Where opening the app got, while it has a page, for Report a Problem (see [MailDraft.opening]). */
    fun opening(id: UUID): String? = pages[id]?.let { MailDraft.opening(it.gate.value, it.loadFailure) }

    /** [id]'s Send feedback, while its page is live. */
    fun feedback(id: UUID): StateFlow<FeedbackDraft?>? = pages[id]?.feedback

    /** Every app but [open] is closed, so its Send feedback goes. */
    fun appClosed(open: UUID?) {
        for (page in pages.values) if (page.app.id != open) page.feedback.value = null
    }

    /**
     * Drops a page whose route is stale, or whose renderer went, unless the pool already replaced
     * it. One that [showedCopy] has a replacement that opens that copy at once, as it was.
     */
    fun replace(page: AppPage, showedCopy: AppPage.ShownCopy? = null) {
        if (pages[page.app.id] !== page) return
        discard(page.app.id)
        if (showedCopy != null) this.showedCopy[page.app.id] = showedCopy
        revision.value += 1
    }

    /** Drops every page whose app's route changed since it was made (see [Routing.mayLoad]). */
    fun discardStaleRoutes() = discard { !Routing.mayLoad(it.node, nodes.node(it.app)) }

    private fun discard(matches: (AppPage) -> Boolean) {
        val ids = pages.filterValues(matches).keys.toList()
        if (ids.isEmpty()) return
        ids.forEach(::discard)
        revision.value += 1
    }

    fun discard(id: UUID) {
        showedCopy.remove(id)
        val page = pages.remove(id) ?: return
        recent.remove(id)
        page.destroy()
    }

    /** Pages off screen go, oldest first, except those downloading, which go at a later trim. */
    fun trim(keeping: Int) {
        for (id in recent.drop(keeping)) {
            val page = pages[id] ?: continue
            if (id != onScreen && !page.isDownloading) discard(id)
        }
    }

    private fun touch(id: UUID) {
        recent.remove(id)
        recent.add(0, id)
    }

    companion object {
        internal fun stopCapture(captures: Collection<PageCapture>) = captures.forEach { it.stop(byOvenlight = true) }

        internal fun stopCaptureWhenLocked(scope: CoroutineScope, isLocked: Flow<Boolean>, captures: () -> Collection<PageCapture>) {
            scope.launch { isLocked.collect { locked -> if (locked) stopCapture(captures()) } }
        }

        /**
         * The end of every app view's user agent, so a page can tell it runs in Ovenlight.
         * WebView's own (`... Mobile Safari/537.36`) stays before it, so pages still see a phone's
         * browser. [CLAUDE_HAND_OFF] comes just before Ovenlight's name.
         */
        fun userAgentName(after: String?, version: String? = BuildConfig.VERSION_NAME): String =
            listOfNotNull(after?.let(::reduced), CLAUDE_HAND_OFF, "Ovenlight/${version ?: "?"}").filter { it.isNotEmpty() }.joinToString(" ")

        /**
         * Says this app hands Claude's links to Claude's app ([NavigationPolicy.opensInClaude]): the
         * box page shows Add to Claude and Open Claude only to an agent carrying it.
         */
        private const val CLAUDE_HAND_OFF = "OvenlightClaude/1"

        /**
         * WebView's user agent as Android 17 sends it: no phone model, build or Android version
         * (`Linux; Android 10; K; wv`) and Chrome's major version only. Up to Android 16 it names
         * the model and build, which would tell every app a guest opens which phone they carry;
         * iOS sends no model.
         */
        fun reduced(agent: String): String =
            // Up to the bracket before AppleWebKit, since a model may have brackets of its own: moto g(30).
            agent.replaceFirst(Regex("""\(Linux; Android .*?\)(?= AppleWebKit/)"""), "(Linux; Android 10; K; wv)")
                .replace(Regex("""Chrome/(\d+)\.[\d.]+"""), "Chrome/$1.0.0.0")

        /** Live views: 1 on a low-RAM phone, 2 at 4 GB or less, else 4. */
        fun maxLive(context: Context): Int {
            val activity = context.getSystemService(ActivityManager::class.java)
            if (activity.isLowRamDevice) return 1
            val memory = ActivityManager.MemoryInfo().also(activity::getMemoryInfo)
            return if (memory.totalMem <= 4L * 1024 * 1024 * 1024) 2 else 4
        }
    }
}

/**
 * Pages with a download running, on screen or not: while any is, Ovenlight's window keeps the
 * screen on, since a screen that times out ends them as leaving Ovenlight does. Not the page's
 * view, which counts only while attached: the person may go back to the apps meanwhile. Main
 * thread only.
 */
class DownloadingPages {
    private val pages = mutableSetOf<Any>()
    private val any = MutableStateFlow(false)

    fun busy(page: Any, busy: Boolean) {
        if (busy) pages += page else pages -= page
        any.value = pages.isNotEmpty()
    }

    /** [activity]'s window keeps the screen on while any page downloads, for as long as it lives. */
    fun keepOn(activity: ComponentActivity) {
        activity.lifecycleScope.launch {
            any.collect { on ->
                val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                if (on) activity.window.addFlags(flag) else activity.window.clearFlags(flag)
            }
        }
    }
}

/**
 * A page's alert, confirm or prompt waits for its answer, and anything can take the dialog
 * away (a sheet the Router presents, access ending, a deep link), so the answer goes through
 * here: the first one counts. Kotlin has no deinit, so whatever drops the dialog calls
 * [dropped], which answers with [fallback] unless an answer came first. Used on the main thread.
 */
class DialogAnswer<Value>(private val fallback: Value, handler: (Value) -> Unit) {
    private var handler: ((Value) -> Unit)? = handler

    operator fun invoke(value: Value) {
        val handler = handler ?: return
        this.handler = null
        handler(value)
    }

    /** The dialog went away unanswered. */
    fun dropped() = invoke(fallback)
}

/**
 * Who gets the microphone without the page asking again (Android still asks once for
 * RECORD_AUDIO): the owner's own apps (discovered, or on one of `ownersHosts`), on their own
 * origin. The camera, shared apps, other sites added by address (someone's public Funnel URL
 * among them) and every other origin get Ovenlight's prompt, since WebView has none of its
 * own. Nothing gets either while Ovenlight is locked, or while the page is kept off screen.
 */
object MediaCapturePolicy {
    enum class MediaCaptureType { Microphone, Camera, CameraAndMicrophone }

    enum class PermissionDecision { Prompt, Grant, Deny }

    fun decide(
        type: MediaCaptureType, origin: URI, app: WebApp,
        ownersHosts: Set<String>, locked: Boolean, onScreen: Boolean,
    ): PermissionDecision {
        if (locked || !onScreen) return PermissionDecision.Deny
        val own = type == MediaCaptureType.Microphone && !app.isShared &&
            (app.discovered || Discovery.normalizedHost(app.host) in ownersHosts) &&
            NavigationPolicy.isAppOrigin(origin, app.startURL)
        return if (own) PermissionDecision.Grant else PermissionDecision.Prompt
    }
}

/**
 * Which downloads go ahead: only the app's own files (its origin, or a blob or data URL its
 * pages made). An http(s) one is checked by its URL alone,
 * since Android can't tell which frame started it (docs/security.md). A download leaves
 * Ovenlight only through Ovenlight's Save, Share and Open sheet.
 */
object DownloadPolicy {
    /**
     * iOS's WebKit names the frame of an `<a download>`; Android's DownloadListener names none, so
     * an http(s) download is checked by its URL alone, which must be of the app's own origin
     * ([NavigationPolicy.isAppOrigin]), as a blob URL must. A data URL needs no check: it has no
     * origin, and only a report from the app's page (PageBridge, which no frame of another origin
     * can send) ever matches one with WebView's start. The lock is [PageDownloads]'s `mayStart`.
     */
    fun allows(url: URI, appURL: URI): Boolean = when (url.scheme?.lowercase()) {
        "http", "https", "blob" -> NavigationPolicy.isAppOrigin(url, appURL)
        else -> false
    }

    /**
     * Whether an http(s) download is a file to keep, by the [status] of Ovenlight's own fetch of
     * it, since Android's DownloadListener gives none: a successful one, or one sent as an
     * attachment. 204, 205 and 304 have no body, and the page stays as it is.
     */
    fun isFile(status: Int, disposition: String?): Boolean {
        if (status == 204 || status == 205 || status == 304) return false
        // The type is the part before any `;`, in any case, with spaces allowed around it.
        val type = disposition?.split(';', limit = 2)?.first()?.trimmingWhitespace() ?: ""
        return status in 200..<300 || type.equals("attachment", ignoreCase = true)
    }

    /**
     * The page's name for the file, made safe to write: no folders, no hidden or empty
     * names, and short enough for the file system, keeping the extension.
     */
    fun fileName(suggested: String): String {
        val replaced = buildString {
            suggested.codePoints().forEach { c ->
                if (c.isUnsafeInFileName()) append('-') else appendCodePoint(c)
            }
        }
        val name = replaced.trim { it == '.' || it.isWhitespaceOrNewline() }
        // Foundation takes a suffix with a space in it for no extension.
        val ext = name.substringAfterLast('.', "").takeIf { ' ' !in it } ?: ""
        val suffix = if (ext.isNotEmpty() && ext.utf8Count <= 16) ".$ext" else ""
        val stem = name.removeSuffix(suffix).fittingIn(maxFileNameBytes - suffix.utf8Count)
        return (stem + suffix).ifEmpty { "Download" }
    }

    /**
     * A file's name from its address, for the notice when it fails: the last part of an http or
     * https path. A blob or data URL, or one with no path, has none.
     */
    fun name(url: String): String? {
        val uri = NavigationPolicy.pageURI(url)?.takeIf { it.scheme?.lowercase() in setOf("http", "https") } ?: return null
        val last = uri.path.orEmpty().substringAfterLast('/').ifEmpty { return null }
        return fileName(last)
    }

    /**
     * A Content-Disposition header to read a file's name from, or null when it's longer than
     * any that names a file Ovenlight keeps: [maxFileNameBytes] percent-encoded and plain fit in
     * 2 KB. androidx's parser takes time with the square of a header's length.
     */
    fun disposition(header: String?): String? = header?.takeIf { it.length <= 2 * 1024 }

    /** Well under the 255 bytes ext4 and f2fs allow, as on iOS. */
    const val maxFileNameBytes = 200

    /**
     * Path separators, colons and iOS's `.controlCharacters` (Cc and Cf). A lone surrogate,
     * which a page's script can put in a name and no Swift string holds, too.
     */
    private fun Int.isUnsafeInFileName(): Boolean =
        this == '/'.code || this == '\\'.code || this == ':'.code || this in blankLetters ||
            Character.getType(this).let {
                it == Character.CONTROL.toInt() || it == Character.FORMAT.toInt() || it == Character.SURROGATE.toInt() ||
                    // Android only: line and paragraph breaks, and every space but the plain one, which
                    // the sheet would show as nothing and so hide a name's real extension.
                    it == Character.LINE_SEPARATOR.toInt() || it == Character.PARAGRAPH_SEPARATOR.toInt() ||
                    it == Character.SPACE_SEPARATOR.toInt() && this != ' '.code
            }

    /** Letters that draw as nothing: Braille's blank and the Hangul fillers. */
    private val blankLetters = setOf(0x2800, 0x3164, 0x115F, 0x1160, 0xFFA0)

    private val String.utf8Count: Int get() = toByteArray(Charsets.UTF_8).size

    /**
     * The longest start of the text that fits in [bytes] of UTF-8, in whole characters as people
     * see them, as Swift's `dropLast()` drops them. One pass from the start.
     */
    private fun String.fittingIn(bytes: Int): String {
        val breaks = BreakIterator.getCharacterInstance(Locale.ROOT)
        breaks.setText(this)
        var end = 0
        var used = 0
        while (true) {
            val next = breaks.next()
            if (next == BreakIterator.DONE) return this
            used += substring(end, next).utf8Count
            if (used > bytes) return substring(0, end)
            end = next
        }
    }
}

/**
 * The renderer-end rule, held per app so that no replacement page loses it:
 * - An end counts only while the person can see the page ([PageEdges.visible]): on screen, with
 *   Ovenlight unlocked and visible, in front or paused under another app's dialog.
 * - An end more than 60 seconds after the previous counted end starts the count over.
 * - The third end, each within 60 seconds of the one before, stops the page with failRenderer's
 *   error and no further replacement.
 * - A finished load doesn't start the count over. Only Try Again or Reload does.
 * - A reopen from the launcher ([AppHostView]) turns dialogs the person stopped back on, as Try
 *   Again and Reload do. An unlock doesn't. The count and the stop survive a discard and a
 *   replacement.
 */
class RendererEnds(
    /** Milliseconds on a clock that counts while the phone sleeps. */
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    /** One app's side of the rule, which each page made for it shares. */
    class Rule {
        internal var ends = 0
        internal var lastEnd = 0L
        /** The person stopped the page's dialogs ([PageEdges.quiet]). */
        var dialogsStopped = false
    }

    private val rules = mutableMapOf<UUID, Rule>()

    fun of(id: UUID): Rule = rules.getOrPut(id, ::Rule)

    /** The page's renderer ended, [seen] by the person or not. */
    fun ended(id: UUID, seen: Boolean) {
        if (!seen || exhausted(id)) return
        val rule = of(id)
        val at = now()
        rule.ends = if (rule.ends > 0 && at - rule.lastEnd > WINDOW_MILLIS) 1 else rule.ends + 1
        rule.lastEnd = at
    }

    /** The page stops at its error, rather than load again. */
    fun exhausted(id: UUID): Boolean = (rules[id]?.ends ?: 0) > MAX

    /** Try Again or Reload. */
    fun startOver(id: UUID) {
        val rule = rules[id] ?: return
        rule.ends = 0
        rule.dialogsStopped = false
    }

    companion object {
        const val MAX = 2
        const val WINDOW_MILLIS = 60_000L
    }
}
