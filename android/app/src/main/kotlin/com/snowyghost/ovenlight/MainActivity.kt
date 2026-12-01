package com.snowyghost.ovenlight

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE
import android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import java.net.URI
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : ComponentActivity() {
    private lateinit var unlockPrompt: UnlockPrompt
    private val model get() = OvenlightApp.model
    private val lock get() = model.lock

    /** The screen lock, entered on the system's screen before Android ended the last process. */
    private val screenLockEntered = object : Authenticator {
        override suspend fun authenticate() = Authenticator.Result.Success
    }

    /** The return from a Custom Tab under way. */
    private var returning: Job? = null

    /** Whether to lock waits for the answer of the screen lock asked for again (see onStart). */
    private var lockCheckWaits = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (givesWayToAnotherOvenlight()) return finishAndRemoveTask()
        WebViewSetup.start(applicationContext)
        // As Ovenlight opens, not as its process starts: Android starts it to serve a file another
        // app still reads from the shelf, too.
        if (!model.shelfEmptied) {
            DownloadShelf.emptyAtLaunch(this)
            CaptureFileProvider.emptyAtLaunch(this)
            model.shelfEmptied = true
        }
        unlockPrompt = UnlockPrompt(
            this, confirmedAfterRestart = { lifecycleScope.launch { lock.unlock(screenLockEntered) } },
            confirmAnswered = { confirmed ->
                if (confirmed) lock.screenLockEntered()
                checkLock()
            },
        )
        // Collected while stopped too: the tab is in front then, and Ovenlight comes back over it.
        // A tab waits for the unlock, as iOS's sheets wait under the lock window.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                combine(model.router.sheet, lock.isLocked, lifecycle.currentStateFlow) { sheet, locked, state ->
                    Triple(sheet, locked, state.isAtLeast(Lifecycle.State.STARTED))
                }.collect { (sheet, locked, started) -> sheetChanged(sheet, locked, started) }
            }
        }
        clearNavigationBarScrim()
        model.pool.downloading.keepOn(this)
        // Recents keeps no picture of Ovenlight. Below Android 13 only a secure window does that,
        // always: a navigation gesture takes Recents' picture before Ovenlight is paused.
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false) else window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        // A launch intent is handled once: not again after a restore from process death,
        // and not when Recents replays it (as after a reboot), so an old invite never
        // replays.
        val handled = savedInstanceState?.getBoolean(HANDLED_LAUNCH) ?: false
        if (!handled && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) receive(intent)
        // A screen kept through process death comes back, unless something is already up. The
        // sign-in's tab is none of them: after process death behind it, the launch finds no
        // saved login, so owner mode goes off and the welcome shows ([NodeManager.ownerEnabled]).
        RootSheet.restored(savedInstanceState)?.let { if (model.router.sheet.value == null) model.router.present(it) }
        setContent { Root(model, onUnlock = { lifecycleScope.launch { lock.unlock(unlockPrompt) } }) }
    }

    /**
     * One Ovenlight at a time, whatever started this one. singleTask keeps to that for every
     * start but Recents', which starts a card's Ovenlight in the card's own task, even beside a
     * running one (a link's card that outlived a reboot, say, beside the icon's task), and the
     * two would share pages and a lifecycle. So Ovenlight's other cards go, and when one of them
     * is running, this one goes instead and brings it to the front, so two never draw the same
     * pages.
     */
    private fun givesWayToAnotherOvenlight(): Boolean {
        // A card can go while this runs (swiped away, say), and its calls then throw: it counts as gone.
        val others = getSystemService(ActivityManager::class.java).appTasks.mapNotNull { task ->
            runCatching { task.taskInfo }.getOrNull()
                ?.takeIf { it.taskId != taskId && it.baseIntent.component?.className == MainActivity::class.java.name }?.let { task to it }
        }
        val running = others.firstOrNull { (_, info) -> info.isRunning }?.first
        others.forEach { (task, _) -> if (task !== running) runCatching { task.finishAndRemoveTask() } }
        return running != null && runCatching { running.moveToFront() }.isSuccess
    }

    /**
     * Whether to lock is decided here, before anything draws, so a return after the delay
     * shows the lock screen in its first frame.
     */
    override fun onStart() {
        super.onStart()
        // Back from Google Play with the WebView the update screen asked for.
        WebViewSetup.startIfFound(applicationContext)
        // A share past its time goes on every return, before the lock: the privacy page says
        // the next time Ovenlight opens.
        model.shareHandoff.sweep()
        // Back from Android 10's screen lock screen asked for again before an invite or a
        // removal: its answer arrives after this, and a yes means the time away doesn't count.
        if (unlockPrompt.confirming && unlockPrompt.showingCredentialScreen) lockCheckWaits = true else lock.willBecomeActive()
        model.lifecycle.activityStarted()
    }

    private fun checkLock() {
        lockCheckWaits = false
        lock.willBecomeActive()
    }

    /** Asks for the screen lock again before anything that changes who can open an app, and before a refund (see [UnlockPrompt.confirm]). */
    suspend fun confirmOwner(reason: String): Boolean = unlockPrompt.confirm(reason)

    override fun onResume() {
        super.onResume()
        // The answer always comes before this; should it not, the lock doesn't wait for it any longer.
        if (lockCheckWaits) checkLock()
        lock.screenLockChecked(getSystemService(KeyguardManager::class.java).isDeviceSecure)
        lifecycleScope.launch { lock.didBecomeActive(unlockPrompt) }
        returnedFromTab()
        model.shareMayShow()
    }

    override fun onStop() {
        super.onStop()
        if (isChangingConfigurations) return
        // Android 10's screen lock screen stops Ovenlight without the person leaving it: an
        // excursion. Asked for to unlock, it doesn't start the lock's clock; asked for again
        // before an invite or a removal, it does, as a picker does, until its answer (see onStart).
        if (unlockPrompt.showingCredentialScreen) model.lifecycle.beginExcursion(forScreenLock = true)
        if (!unlockPrompt.showingCredentialScreen || unlockPrompt.confirming) lock.didEnterBackground()
        model.lifecycle.activityStopped()
        // On every stop, an excursion's too: Android may freeze or end the process from here.
        model.pool.flushCookies()
    }

    /**
     * Tailscale's sign-in and Machines pages show in a Custom Tab, an excursion. When the
     * router closes the sheet (the phone connected) while the tab is in front, Ovenlight comes
     * back over it.
     */
    private suspend fun sheetChanged(sheet: RootSheet?, locked: Boolean, started: Boolean) {
        val open = model.openTab
        if (open != null && open.id != sheet?.id) {
            model.openTab = null
            if (!started) {
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
            model.router.sheetDismissed()
        }
        val url = when (sheet) {
            is RootSheet.Login -> sheet.url
            RootSheet.Approve -> machinesPage
            else -> return
        }
        // A tab opens only from Ovenlight in front and unlocked; one already open (in front of a
        // recreated activity, say) is returned from rather than opened again.
        if (model.openTab != null || locked || !started) return
        CustomTabs.awaitSession()
        // Unlocked and in front after the wait, with the page still wanted.
        if (!model.router.stillWanted(sheet, model.nodes.signInPending) || lock.isLocked.value || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        model.openTab = sheet
        model.router.sheetAppeared()
        val opened = CustomTabs.open(this, url, model.lifecycle, keepAlive = true)
        if (opened == CustomTabs.Opened.Failed) {
            model.openTab = null
            model.router.sheet.value = null
            model.router.sheetDismissed()
        } else if (sheet is RootSheet.Login && sheet.signIn) {
            model.nodes.signInPageOpened(keptAlive = opened == CustomTabs.Opened.KeptAlive)
        }
    }

    /**
     * Back from the tab, closed or left behind: its sheet closes at once, so Connect can open it
     * again, and Connect my computer's wait ends at once ([NodeManager.signInPageClosed]).
     * Android may have frozen Ovenlight meanwhile, so the node gets up to 10 seconds to say
     * where the sign-in got: still waiting for approval goes on to the Machines page, as on iOS,
     * unless something else has been opened since (Set up my computer, brought back, is no other).
     */
    private fun returnedFromTab() {
        val open = model.openTab ?: return
        // Before the sheet closes, whose close alone would end the wait without backing out.
        if (open is RootSheet.Login) model.nodes.signInPageClosed()
        model.router.sheet.value = null
        if (open !is RootSheet.Login) return
        val owner = model.nodes.owner
        returning?.cancel()
        returning = lifecycleScope.launch {
            val state = withTimeoutOrNull(10_000) { owner.state.first { it !is NodeState.NeedsLogin && it != NodeState.Idle && !it.isBusy } } ?: return@launch
            val router = model.router
            val clear = router.sheet.value.let { it == null || it == RootSheet.SetUpComputer }
            if (state == NodeState.AwaitingApproval && clear && router.openApp.value == null) router.present(RootSheet.Approve)
        }
    }

    /**
     * Back with nothing left to go back through: Android finishes Ovenlight through this, always
     * on 10 and 11, and later unless the launcher opened it and nothing has arrived since (a link,
     * say). It goes behind instead, so its card stays in Recents however it was opened, and a card
     * never outlives its Ovenlight to start a second one. Overridden here rather than handled as a
     * Back callback, which would take the system's back-to-home animation away.
     */
    override fun finishAfterTransition() {
        moveTaskToBack(true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receive(intent)
    }

    // enableEdgeToEdge sets its scrim again on every configuration change, and the activity
    // handles rotation and dark mode itself, so it comes off again after each.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        window.decorView.post { clearNavigationBarScrim() }
    }

    private fun clearNavigationBarScrim() {
        window.isNavigationBarContrastEnforced = false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(HANDLED_LAUNCH, true)
        RootSheet.save(model.router.sheet.value, outState)
    }

    /** A link: an App Link to an invite, `ovenlight://join` or `ovenlight://open`, held while locked. */
    private fun receive(intent: Intent) {
        DebugLaunch.receive(this, intent)
        // A tapped notification: Ovenlight, and the app it names, or for an Offline Alert or the free month's reminder Pilot Light, when a key opens it.
        if (intent.action == AndroidNotices.OPEN_NOTIFICATION) {
            if (AndroidNotices.reminder(intent)) model.openReminder() else AndroidNotices.sealed(intent)?.let { model.openNotification(it, AndroidNotices.node(intent)) }
            return
        }
        if (intent.action != Intent.ACTION_VIEW) return
        val url = intent.dataString?.let { runCatching { URI(it) }.getOrNull() } ?: return
        // The link goes in front of an invite not yet made, as iOS's composer goes with the sheet
        // under it. One being made or not sent yet stays, since its link shows only once.
        val composer = model.composer
        composer.value?.let { if (!it.holdsLinks) composer.value = null }
        model.handleLink(url)
    }

    private companion object {
        const val HANDLED_LAUNCH = "handledLaunch"

        /** Tailscale's device list, where a new device waits for approval. */
        val machinesPage = URI("https://console.tailscale.com/admin/machines")
    }
}

@Composable
private fun Root(model: AppModel, onUnlock: () -> Unit) {
    OvenlightTheme {
        val state by WebViewSetup.state.collectAsState()
        val context = LocalContext.current
        LockGate(model.lock, onUnlock, showing = { model.router.sheet.value?.id ?: model.router.openApp.value?.id }) {
            when (val s = state) {
                is WebViewSetup.State.NeedsUpdate -> WebViewUpdateScreen(s) { MailDraft.contactUs(context, model.nodes) }
                WebViewSetup.State.Ready -> RootView(model)
                WebViewSetup.State.Starting -> Unit
            }
        }
    }
}

/**
 * [content] under the lock. While locked, nothing is in the activity's window, so neither
 * TalkBack nor a keyboard can reach what's behind the lock. What it held, text typed in a field
 * among it, comes back, and so does the keyboard of a page's field that had it ([KeyboardAtLock]),
 * while [showing] still names what showed as the lock came: Ovenlight's sheet or open app, by its
 * id, since a sheet or an app may be built anew as the same one.
 */
@Composable
internal fun LockGate(lock: LockManager, onUnlock: () -> Unit, showing: () -> Any? = { null }, content: @Composable () -> Unit) {
    val locked by lock.isLocked.collectAsState()
    val saved = rememberSaveableStateHolder()
    val keyboard = remember { KeyboardAtLock() }
    if (!locked) {
        saved.SaveableStateProvider("root", content)
        WatchKeyboard(lock, keyboard, showing)
    }
    GiveKeyboardBack(locked, keyboard, showing)
    LockWindow(lock, locked, onUnlock)
}

/**
 * The page whose field had the keyboard as Ovenlight last had the focus, unlocked, its
 * [PageWebView.pageChanges] then, and what Ovenlight showed ([LockGate]). The lock comes up as
 * Ovenlight comes back, and leaving had put the keyboard away, so that moment is the last one
 * Ovenlight saw it. Kept in memory only.
 */
private class KeyboardAtLock {
    var page: PageWebView? = null
    var pageChanges = 0
    var showing: Any? = null
}

/** Keeps [keyboard] to what Ovenlight's window shows while it has the focus and is unlocked. */
@Composable
private fun WatchKeyboard(lock: LockManager, keyboard: KeyboardAtLock, showing: () -> Any?) {
    val root = LocalView.current
    val activityWindow = LocalActivity.current?.window
    DisposableEffect(root) {
        // Leaving takes the window's focus first and the keyboard after, and the lock takes the
        // page out of the window before its keyboard goes: neither is read.
        fun look() {
            if (lock.isLocked.value || !root.hasWindowFocus()) return
            val shown = ViewCompat.getRootWindowInsets(root)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            keyboard.page = (root.findFocus() as? PageWebView)?.takeIf { shown }
            keyboard.pageChanges = keyboard.page?.pageChanges ?: 0
            keyboard.showing = keyboard.page?.let { showing() }
        }
        val layout = ViewTreeObserver.OnGlobalLayoutListener(::look)
        val focus = ViewTreeObserver.OnGlobalFocusChangeListener { _, _ -> look() }
        // A page may rewrite its address as the person types (history.replaceState), so the count
        // is taken again as the window leaves. A move after that is one while away or locked.
        val window = ViewTreeObserver.OnWindowFocusChangeListener {
            if (it) look() else keyboard.pageChanges = keyboard.page?.pageChanges ?: 0
        }
        root.viewTreeObserver.run {
            addOnGlobalLayoutListener(layout)
            addOnGlobalFocusChangeListener(focus)
            addOnWindowFocusChangeListener(window)
        }
        onDispose {
            root.viewTreeObserver.run {
                removeOnGlobalLayoutListener(layout)
                removeOnGlobalFocusChangeListener(focus)
                removeOnWindowFocusChangeListener(window)
            }
            // As the lock comes, the window stops asking for the page's keyboard, or Android brings
            // it back by itself after the unlock, ahead of the WebView's own (GiveKeyboardBack).
            // Android 10 has no such ask.
            if (lock.isLocked.value && keyboard.page != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                activityWindow?.insetsController?.hide(WindowInsets.Type.ime())
            }
        }
    }
}

/**
 * After an unlock, the keyboard comes back to the page that had it ([KeyboardAtLock]), once
 * Ovenlight's window and the page have the focus again, within [KEYBOARD_BACK_MILLIS]. Not if the
 * unlock led elsewhere: another app's page, a page asked for or moved to, or another window over
 * Ovenlight's (a sheet, the system's or another app's). Where it led is what Ovenlight shows past
 * the lock, its open app or a sheet by id as the unlock sets it, not which window gets the focus
 * first. Where a sheet's own window, such as the share picker's, takes the focus first, the wait
 * runs out and the keyboard stays down. The check of what shows decides only when Ovenlight's
 * window gets the focus first.
 *
 * The page's focused field gets the focus anew ([FOCUS_AGAIN]), and the WebView brings its
 * keyboard up as for any field a page focuses after the person has tapped in it. Out of its
 * window, the WebView forgot that the field has the focus, and the page doesn't always tell it
 * again, so a keyboard shown from here alone would type into nothing. A page that moved gets
 * none. With the window's ask for a keyboard cleared as the lock came ([WatchKeyboard]) and
 * Android's own return held off, the WebView's show is the only one, so Chromium's scroll to the
 * field lands as the page makes room. A field the walk can't reach, such as one in a cross-origin
 * frame, gets its keyboard back at one tap.
 */
@Composable
private fun GiveKeyboardBack(locked: Boolean, keyboard: KeyboardAtLock, showing: () -> Any?) {
    val window = LocalActivity.current?.window
    LaunchedEffect(locked) {
        if (locked) return@LaunchedEffect
        val page = keyboard.page ?: return@LaunchedEffect
        val pageChanges = keyboard.pageChanges
        val shown = keyboard.showing
        keyboard.page = null
        keyboard.showing = null
        // A keyboard that was up as the window left may come back by itself as the window gets the
        // focus again, to whatever field has it by then: Android's own, unless the window asks for
        // none, and the WebView's, when it still knows its field. Android's is held off every time,
        // so the field's own focus below brings the only keyboard and Chromium's scroll lands as the
        // page makes room.
        val mode = window?.attributes?.softInputMode
        if (mode != null) window.setSoftInputMode(mode and SOFT_INPUT_MASK_STATE.inv() or SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        try {
            withTimeoutOrNull(KEYBOARD_BACK_MILLIS) {
                // The lock's window fades out first, and Ovenlight's own gets the focus once it has gone.
                while (!(page.hasWindowFocus() && page.isFocused)) delay(50)
                if (page.pageChanges == pageChanges && showing() == shown) page.evaluateJavascript(FOCUS_AGAIN, null)
                else page.context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(page.windowToken, 0)
            }
        } finally {
            if (mode != null) window.setSoftInputMode(mode)
        }
    }
}

/** How long after an unlock the keyboard may still come back: the lock's fade and the window's focus take a moment. */
private const val KEYBOARD_BACK_MILLIS = 1_000L

/**
 * The start of a function that sets `e` to what has the focus in the page, going down through open
 * shadow roots and same-origin frames to the field itself, as AppPage's useScript does, and returns
 * at a frame it can't see into. [FOCUS_AGAIN]'s, and the keyboard's guard's (AppHostView).
 */
internal const val FOCUSED_ELEMENT =
    "let e = document.activeElement; " +
        "while (e?.shadowRoot?.activeElement || e?.tagName === 'IFRAME') { " +
        "if (e.tagName !== 'IFRAME') { e = e.shadowRoot.activeElement; continue; } " +
        "let inner = null; try { inner = e.contentDocument?.activeElement; } catch {} if (!inner) return; e = inner; } "

/**
 * Takes the focus from what has it in the page and gives it back a frame later, so that the
 * WebView sees the field go and come back in that order and shows the keyboard for it. The focus
 * itself scrolls nothing, since the page still has its full height then: the WebView's show
 * scrolls the field above the keyboard as the page makes room for it.
 */
private const val FOCUS_AGAIN =
    "(() => { $FOCUSED_ELEMENT" +
        "if (e && e !== e.ownerDocument.body) { e.blur(); " +
        "requestAnimationFrame(() => requestAnimationFrame(() => e.focus())); } })()"

/**
 * The lock screen, in a window of its own, added as the lock comes. A window added later stacks
 * above every window the activity already has, so whatever a page left open (a picker, a menu,
 * a dialog Android shows again as Ovenlight returns) stays under the lock and out of reach.
 * After an unlock the lock screen stays lit and fades out, then the window goes.
 */
@Composable
private fun LockWindow(lock: LockManager, locked: Boolean, onUnlock: () -> Unit) {
    val shown = remember { MutableTransitionState(locked) }.apply { targetState = locked }
    if (!shown.currentState && !shown.targetState) return
    val authenticating by lock.isAuthenticating.collectAsState()
    val error by lock.lastError.collectAsState()
    // Back goes to the activity, which has nothing left to go back through, so Ovenlight goes behind.
    val back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    // Compose makes the dialog's window anew when the density changes (text or display size, a
    // fold), leaving a frame with no lock above a page's picker: the window keeps the density it
    // was made with, and its content gets the current one.
    val density = LocalDensity.current
    val madeWith = remember { density }
    CompositionLocalProvider(LocalDensity provides madeWith) {
        Dialog(
            onDismissRequest = { back?.onBackPressed() },
            properties = DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            CompositionLocalProvider(LocalDensity provides density) { LockWindowContent(shown, locked, authenticating, error, onUnlock) }
        }
    }
}

@Composable
private fun LockWindowContent(
    shown: MutableTransitionState<Boolean>, locked: Boolean, authenticating: Boolean, error: String?, onUnlock: () -> Unit,
) {
    FullScreenDialogBars()
    // Not guarded from overlays as Ovenlight's prompts are: a tap on Unlock only opens the
    // system's prompt, and the guard would drop every tap under a screen-dimming app.
    // As the activity's window: no scrim behind the navigation bar, and no dialog animation
    // or dim, so it shows at once and fades over the content alone.
    val view = LocalView.current
    SideEffect {
        view.dialogWindow()?.run {
            isNavigationBarContrastEnforced = false
            setWindowAnimations(0)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
    }
    AnimatedVisibility(shown, enter = EnterTransition.None, exit = fadeOut(tween(300))) {
        LockScreen(isLocked = locked, isAuthenticating = authenticating, lastError = error, onUnlock = onUnlock)
    }
}
