package com.snowyghost.ovenlight

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.icu.text.Normalizer2
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import java.io.File
import java.net.URI
import java.time.LocalDate
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class OvenlightApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // WebView and the core start for Ovenlight's screen or the work that needs them, not for every push.
        TailnetCore.start(this)
        CopyStore.start(this)
        model = AppModel(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        model.pool.trimMemory(level, away = model.lifecycle.isAway)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        model.pool.fontScaleChanged(newConfig.fontScale)
    }

    companion object {
        /** Made once per process, so a configuration change keeps the lock as it is, and a restore after process death locks by the lock's own rule (see [LockManager]). */
        lateinit var model: AppModel
            private set

        /**
         * Whether this phone has kept anything: apps, invites or a node. Apps and invites live
         * in [ovenlight] (filesDir/Ovenlight), each node's state in [nodes]
         * (noBackupFilesDir/tailscale).
         */
        fun hasSavedData(ovenlight: File, nodes: File): Boolean {
            // A failed join, leaving the last network and removing the last app each leave an
            // empty list, `[]`; a file whose size can't be read (0) still counts.
            if (listOf("apps.json", "memberships.json").any { File(ovenlight, it).let { file -> file.exists() && file.length() != 2L } }) {
                return true
            }
            // Stop Using My Own Computers and leaving the last network leave the folder empty;
            // a listing that fails still counts it.
            return nodes.exists() && nodes.list()?.isEmpty() != true
        }
    }
}

/**
 * What the screens share, made once per process: the lock, the router, the nodes, the apps and
 * the guests, and what each does when another changes (iOS's RootView). Main thread only.
 */
class AppModel(context: Context) {
    val scope = MainScope()
    private val preferences = PreferencesStore(context)
    private val ovenlight = File(context.filesDir, "Ovenlight")
    private val nodesDirectory = File(context.noBackupFilesDir, "tailscale")

    /** Lives with the process, never in saved instance state. */
    val lock = LockManager(
        preferences, hasSavedData = { OvenlightApp.hasSavedData(ovenlight, nodesDirectory) }, now = SystemClock::elapsedRealtime,
        bootCount = { android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 0) },
    )
    // No page before WebView is ready: the update screen holds every one back.
    val router = Router(
        isLocked = { lock.holdsLinks }, apps = { registry.apps }, webViewReady = { WebViewSetup.state.value == WebViewSetup.State.Ready }, prepare = { if (WebViewSetup.state.value == WebViewSetup.State.Ready) pool.page(it) },
        openPage = { app, url, node -> if (WebViewSetup.state.value == WebViewSetup.State.Ready) pool.page(app).open(url, node) },
        holdsScreen = { composer.value?.holdsLinks == true || openFeedback?.value?.holdsLinks == true },
    )
    val nodes = NodeManager(
        TailnetCore, preferences, MembershipStore(ovenlight), nodesDirectory, scope, Dispatchers.IO, SystemClock::elapsedRealtime,
        log = { OvenlightLog.i(it) }, debugBuild = BuildConfig.DEBUG,
    )
    val pool = WebViewPool(context, nodes, scope, lock.isLocked).also { TailnetCore.calls = it::called }

    // Pilot Light: each app's push key, registered with its connector, which seals copies for it
    // in the mailbox. Everything kept for it is in noBackupFilesDir, never backed up.
    private val pilotLightFiles = File(context.noBackupFilesDir, "Ovenlight")
    // Sealed under a Keystore key with no lock limit, so a locked phone that has been unlocked
    // since it started opens a wake's revocation, as iPhone's keys are readable after the first
    // unlock. Keystore holds no X25519 key below Android 13, so the push keys can't live there.
    private val pushKeys = PushKeys(
        File(pilotLightFiles, "push-keys.json"), KeystoreSeal(context.getSystemService(KeyguardManager::class.java), "pilot-light-push-keys", unlockedOnly = false),
        Sealing.GoCore,
    )
    private val notices = AndroidNotices(context)
    private val firebase = FirebasePush(context)
    private val relay = PilotLightRelay.url(preferences, BuildConfig.DEBUG)
    // One client for every call to the relay, so they share its connections.
    private val relaySession = PilotLightRelay.session(relay)
    val push = PushRegistration(
        pushKeys, preferences, nodes, scope, notices, PushAddressStandIn.address(context, firebase), apps = { registry.apps }, appsReadInFull = { registry.readInFull },
        log = { OvenlightLog.i(it) }, relay = relay, relaySession = relaySession, forgetPage = router::forgetPage,
        closePages = { guests.closePages(appsAt(it)) }, sdk = Build.VERSION.SDK_INT,
    )
    private val delivery = PushDelivery({ pushKeys.all() }, Sealing.GoCore, notices, PushSeen(preferences), push::isOn, answerClaim = push::answerClaim, node = push::pinnedNode) { record ->
        mailbox.wake(record) { BackgroundJobs.fetchCopies(context) }
    }

    /** The line before Android's notification question, while it shows (see [askForNotifications]). */
    val notificationPrompt = MutableStateFlow<String?>(null)
    private val ledger = MailboxLedger(File(pilotLightFiles, "mailbox.json"))
    private val box = Mailbox(relay, relaySession, CopyStore.shared, ledger, File(pilotLightFiles, "mailbox"), Sealing.GoCore)

    private val webData = WebProfiles(context, discard = pool::discard, mailbox = box, forgetPush = { push.forget(it, registry.apps) })
    val registry: AppRegistry = AppRegistry(
        ovenlight, session = nodes::fetch, webData = webData,
        iconPNG = { withContext(Dispatchers.Default) { IconDecoder.png(it) } }, scope = scope,
    )
    val guests: GuestManager = GuestManager(
        nodes, registry, router, scope, SystemClock::uptimeMillis, log = { OvenlightLog.i(it) }, isOnline = { TailnetCore.online.value }, renewPushKey = { app -> push.renew(app) { rekey -> mailbox.wipe(app, rekey) } },
        owesRemoval = push::owes, deviceRemoved = push::deviceRemoved,
    ).also { pool.guests = it }

    /** The mailbox's fetches, which phase 2's wakes call too (see [MailboxRefresh]). */
    val mailbox: MailboxRefresh = MailboxRefresh(
        box, pushKeys, Sealing.GoCore, CopyStore.shared, apps = { registry.apps }, accessEnded = guests::accessEnded, scope,
        hasPilotLight = push::hasPilotLight, online = { TailnetCore.online.value }, closePages = { guests.closePages(listOf(it)) }, copySession = nodes::copySession, log = { OvenlightLog.i(it) },
    ).also {
        pushKeys.lost = it::lost
        pool.mailbox = it
        guests.starters = it
    }
    val sharing = OwnerSharing(nodes, preferences, scope, SystemClock::elapsedRealtime, log = { OvenlightLog.i(it) })

    /** The owner's Pilot Light: Google Play's billing starts only on an owner's phone or one that bought (see [PilotLightStore.cameToFront]). */
    val pilotLight = PilotLightStore(
        preferences,
        OwnerComputers(nodes, sharing),
        makeBilling = { updated -> PlayBillingStandIn.billing(context, PlayBilling(context, updated)) },
        scope = scope,
        sendTest = { proof, on ->
            PilotLightTest.sendIfDue(
                proof, on, push.fcmAddress, pushKeys, Sealing.GoCore, preferences, shows = { notices.enabled && notices.allows(PushChannels.PILOT_LIGHT) },
                confirmed = push::confirmed,
            ) { PilotLightTest.post(relay, relaySession, it) }
        },
        forgetTestKey = { if (withContext(Dispatchers.IO) { pushKeys.delete(PushKeys.SELF_HOST) }) push.updateGrants() },
        notificationsAllowed = { Build.VERSION.SDK_INT < 33 || RuntimePermissions.holds(context, Manifest.permission.POST_NOTIFICATIONS) },
        turnedOn = { push.registerAgain() },
        openManage = { PilotLightStore.openManage(context) },
        settleLater = { BackgroundJobs.settle(context) },
        now = SystemClock::elapsedRealtime,
        log = { OvenlightLog.i(it) },
        requestRefund = { proof, order -> PilotLightRefund.post(relay, relaySession, proof, order) },
        // Where guests are left out: owner mode on and an account signed in, which a guest's phone never has.
        signedIn = { nodes.ownerEnabled.value && !nodes.ownerHasNoAccount },
        remindAt = { slot, at -> BackgroundJobs.remindAt(context, slot, at) },
        remindNone = { BackgroundJobs.remindNone(context) },
        postReminder = notices::postReminder,
        takeBackReminder = notices::takeBackReminder,
    // A restart forgets the job; the next process asks for it again.
    ).also { if (it.unsettled) BackgroundJobs.settle(context) }

    /** Ovenlight's own rating question at a moment of success, in the phone's local days (see [RatingPrompt]). */
    val rating = RatingPrompt(preferences, BuildConfig.VERSION_NAME) { LocalDate.now().toEpochDay() }

    /** The invite composer, over whatever opened it (see [InviteComposer]). */
    val composer = MutableStateFlow<InviteComposer?>(null)

    /** The router's sheet showing in a Custom Tab, kept with the process so a recreated activity returns from it. */
    var openTab: RootSheet? = null

    /** Last session's downloads and captures are gone, once a process (see MainActivity.onCreate). */
    var shelfEmptied = false
    val lifecycle = AppLifecycle(
        scope, SystemClock::elapsedRealtime, setAway = {
            nodes.pollingPaused = it
            pool.timersPaused = it
            KeepWarmSession.setAway(it)
        }, stopCapture = pool::stopCapture, closeNodes = nodes::closeAll,
        cameToFront = { didBecomeActive(context) },
    )

    /** Missing icons being fetched, each app's once its node is connected; the next return starts over. */
    private var iconRefresh: Job? = null

    /** The open app's Send feedback, while its page is live. */
    private val openFeedback: StateFlow<FeedbackDraft?>? get() = router.openApp.value?.let { pool.feedback(it.id) }

    /** Waits for the open app's Send feedback to close, for what it holds back. */
    private var feedbackWait: Job? = null

    internal val shareHandoff = ShareHandoff(context)

    /**
     * A link from outside, which opens a screen or another app and so closes the open one: while
     * its Send feedback has a send under way or a note (see [FeedbackDraft.holdsLinks]), the link
     * waits until that closes, however it closes, as on iOS. A link that goes straight through
     * drops one still waiting, so the newest link always wins. A tapped notification waits the
     * same way ([openNotification]).
     */
    fun handleLink(url: URI) = afterFeedback { router.handle(url) }

    /** Runs [open] now, or once the open app's Send feedback lets it (see [handleLink]). */
    private fun afterFeedback(open: () -> Unit) {
        if (openFeedback?.value?.holdsLinks != true) {
            router.heldLink = null
            return open()
        }
        router.heldLink = open
        waitForFeedback()
    }

    /** A link first. A share's file stays, and shows at the next look ([shareMayShow]). */
    private fun waitForFeedback() {
        val feedback = openFeedback ?: return
        if (feedbackWait?.isActive == true) return
        feedbackWait = scope.launch {
            feedback.first { it == null }
            feedbackWait = null
            if (!router.holdEnded()) shareMayShow()
        }
    }

    /**
     * A share waiting in the hand-off shows its picker, only past the lock and in front, and once
     * a question at the root has closed. Looks each time any of those changes, and as a page
     * closes to the launcher, since nothing else looks then.
     */
    fun shareMayShow() {
        if (lock.holdsLinks || !lifecycle.started || guests.notice.value != null || notificationPrompt.value != null || rating.shown.value) return
        // As a link goes in front of an invite not yet made (MainActivity.receive).
        if (shareHandoff.file.exists()) composer.value?.let { if (!it.holdsLinks) composer.value = null }
        router.shareMayShow(shareHandoff)
        if (router.shareItem.value == null) return
        pool.shareFailure.value = null
        if (openFeedback?.value?.holdsLinks == true) waitForFeedback()
    }

    /** [app] as listed now, if a tap may still send [item] to it. Locked, the picker's still there past the lock. */
    fun shareMaySend(item: ShareItem, app: WebApp): WebApp? =
        router.mayStillSend(item, app, registry.apps, shareHandoff)?.takeUnless { lock.holdsLinks }

    /** A Firebase message, on the main thread (OvenlightMessagingService). */
    suspend fun pushReceived(data: Map<String, String>) = delivery.receive(data)

    /** Firebase's address, as the messaging service hands it: the answer to a registration waiting for one, or a new one. */
    fun pushRegistered(address: String) {
        if (!firebase.registered(address)) push.addressChanged(address)
    }

    /** Android shows Ovenlight's notifications at all, as it last said. */
    val notificationsEnabled: StateFlow<Boolean> get() = push.notificationsEnabled
    val sleepAlertShows: StateFlow<Boolean> get() = push.sleepAlertShows

    /** Android blocked or allowed Ovenlight's notifications or a channel, or the person answered its question. */
    fun notificationsChanged() = push.registerAgain()

    private val paused = MutableStateFlow(false)

    /** Android would pause Ovenlight if left unopened ([UnusedAppPause]), as it said at the last return to the front. Never saved. */
    val unusedAppPause: StateFlow<Boolean> get() = paused

    private fun readUnusedAppPause(context: Context) = UnusedAppPause.read(context) { paused.value = it }

    /**
     * An app menu's Notifications switch. Turned on while Android blocks them, it asks Android
     * where it still can, else opens Ovenlight's notification settings there.
     */
    fun setNotifications(on: Boolean, app: WebApp, context: Context) {
        push.setOn(on, app)
        if (!on || push.alerts(app)) return
        if (!notices.enabled && Build.VERSION.SDK_INT >= 33 && !RuntimePermissions.holds(context, Manifest.permission.POST_NOTIFICATIONS)) {
            push.asked()
            RuntimePermissions.request(context, listOf(Manifest.permission.POST_NOTIFICATIONS), refusedForGood = { RuntimePermissions.openNotificationSettings(context) }) {
                notificationsChanged()
            }
        } else {
            RuntimePermissions.openNotificationSettings(context, PushChannels.app(app.host).takeIf { notices.enabled })
        }
    }

    /**
     * The person closed an app, [opened] or not. Once it has finished closing, the rating prompt
     * sees where that left them: the launcher, unless the lock came over it.
     */
    fun appClosed(opened: Boolean) {
        router.afterClear {
            if (lock.isLocked.value) return@afterClear
            val welcome = registry.apps.isEmpty() && !nodes.ownerEnabled.value && nodes.memberships.memberships.isEmpty()
            rating.appClosed(
                when {
                    !opened -> RatingPrompt.Place.OverAnError
                    welcome -> RatingPrompt.Place.Welcome
                    else -> RatingPrompt.Place.Launcher
                },
            )
        }
    }

    /** Settings, Pilot Light opened: Play's plans and purchases, and each computer's Pilot Light. */
    fun pilotLightOpened() {
        scope.launch { pilotLight.opened(registry.apps) }
    }

    /** While Pilot Light is open: it looks again as the owner's node comes up, and as their computers come online or their apps are found. */
    suspend fun pilotLightOpen() = pilotLight.lookAgainWhileOpen(
        combine(nodes.ownerEnabled, nodes.owner.state, nodes.owner.status, nodes.owner.discovered) { _, _, _, discovered ->
            (if (nodes.ownerIsConnected) nodes.ownersOnlineHosts else null) to discovered.map { it.host }.toSet()
        },
    ) { registry.apps }

    /** A change to a computer's Offline Alert, from the Pilot Light screen. */
    fun changeSleepAlert(host: String, wanted: SleepAlert) {
        scope.launch { pilotLight.changeAlert(host, wanted) }
    }

    /** Restore subscription, then [found] with what it found to say, if anything. */
    fun pilotLightRestore(found: (String?) -> Unit) {
        scope.launch { found(pilotLight.restoreStarted()) }
    }

    /** The Pilot Light screen came back into view: Play is asked again, with no question for the person ([PilotLightStore.restore]). */
    fun pilotLightAskAgain() {
        scope.launch { pilotLight.restore(asking = false) }
    }

    /** Request a refund, confirmed: the store holds what it said for the screen (see [PilotLightStore.refund]). */
    fun pilotLightRefund() {
        scope.launch { pilotLight.refund() }
    }

    /**
     * A tapped notification: the app its sealed message names, at its page from the app node [node]
     * it was posted for, once a key opens it, and as a link waits for Send feedback. An Offline Alert
     * or its all-clear: Pilot Light's screen.
     */
    fun openNotification(sealed: String, node: String?) {
        scope.launch {
            val target = suspend { withContext(Dispatchers.IO) { PushRendering.target(sealed, pushKeys.all(), Sealing.GoCore) } }
            push.openTap(target, node, pilotLight = { afterFeedback(router::openPilotLight) }) { host, path, pinned ->
                afterFeedback(router.notification(host, path, pinned))
            }
        }
    }

    /** A tapped free month reminder: Pilot Light's screen, as an Offline Alert opens it, and only if no later tap came. */
    fun openReminder() {
        scope.launch { push.openTap({ PushRendering.TapTarget.PilotLight }, null, pilotLight = { afterFeedback(router::openPilotLight) }) { _, _, _ -> } }
    }

    /** Holds each app's host to the app node it was pinned to, at a read of [node] ([NodePins]). */
    private suspend fun followNodes(node: MembershipNode, status: TailnetStatus): Set<String> =
        push.followNodes(status, registry.apps.filter { !it.isStarter && nodes.node(it) === node }, ::wipeForNode)

    /**
     * What the phone kept from [app]'s host's old app node goes (PushRegistration.nodeChanged): every
     * page at the host closes, each app's store loses what the old node's pages could replay
     * ([WebProfiles.clearReplayed]) and its copy, which comes back from the new node at the next
     * look, with the key made anew in between ([rekey]).
     */
    private suspend fun wipeForNode(app: WebApp, rekey: suspend () -> Unit) {
        val sharing = appsAt(setOf(Discovery.normalizedHost(app.host)))
        guests.closePages(sharing)
        for (each in sharing) webData.clearReplayed(each.dataStoreID)
        mailbox.wipe(app, rekey)
    }

    /** Every app at [hosts], each with pages of its own. */
    private fun appsAt(hosts: Set<String>): List<WebApp> = registry.apps.filter { !it.isStarter && Discovery.normalizedHost(it.host) in hosts }

    /** A tapped page's node answered that it's another (AppPage): the host's node changed, and the app opens at its start page. */
    private fun otherNode(app: WebApp) {
        scope.launch {
            push.nodeChanged(app, null, ::wipeForNode)
            router.openNotification(app.host, null, null)
        }
    }

    /**
     * Android 13 and later start every app with notifications off, so Ovenlight asks once, while
     * it's in front, when a computer's reply first says its app can send this phone
     * notifications ([PushRegistration.askFor]), with a line naming the app first, as the
     * iPhone's question for a guest does.
     */
    private fun askForNotifications() {
        if (!ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) || notificationPrompt.value != null || notificationPromptPutAside) return
        push.askWhenClear({ registry.apps }, Build.VERSION.SDK_INT, router::afterClear) { app -> notificationPrompt.value = PushCopy.prompt(app.sharedBy, app.name) }
    }

    /** The line was answered: Android's own question follows a Continue, once. */
    fun notificationPromptAnswered() {
        notificationPrompt.value = null
        push.asked()
    }

    /** The line was put aside without Android's question, which it asks again at the next launch. */
    fun notificationPromptDismissed() {
        notificationPrompt.value = null
        notificationPromptPutAside = true
    }

    private var notificationPromptPutAside = false

    init {
        // A message that starts the process finds Firebase started, while this phone has an address.
        if (push.fcmAddress != null) firebase.start()
        push.onNotifies = ::askForNotifications
        // A Pilot Light test that waited for an address goes once there is one.
        push.onAddress = { scope.launch { pilotLight.addressArrived() } }
        // A membership left goes once its connectors have been told (see GuestManager.collectOrphans).
        push.onRemovalSettled = { scope.launch { guests.collectOrphans() } }
        // A deletion Google didn't confirm is tried again at launch and each time the network comes back (rule 6).
        scope.launch { TailnetCore.online.collect { if (it) push.retryDelete() } }
        nodes.canHear = { TailnetCore.online.value && !lifecycle.inExcursion }
        nodes.owner.launcherApps = { registry.apps }
        nodes.appsForCopies = { registry.apps }
        nodes.openApp = { router.openOrOpening }
        nodes.onAnswered = { push.registerAll() }
        nodes.onStatus = { node, status -> followNodes(node, status) }
        pool.otherNode = ::otherNode
        pool.afterNodeChange = { push.afterNodeChange(it.host) }
        nodes.onLooked = { node, answered ->
            mailbox.afterLook(registry.apps.filter { nodes.node(it) === node }, answered)
            // A claim waiting for its computer goes on once the computer answers.
            if (!node.isOwner) guests.resumeClaims(node.id, answered)
        }
        scope.launch {
            registry.appsFlow.drop(1).collect { apps ->
                router.closeIfGone(apps)
                router.appsChanged(apps)
                launch { guests.collectOrphans() }
                // An app discovered or shared after its computer answered registers now, not at the next look.
                push.registerAll()
            }
        }
        // Copies the mailbox staged while the phone was locked open once it's unlocked.
        ContextCompat.registerReceiver(
            context,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    scope.launch { mailbox.finishStaged() }
                }
            },
            IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        scope.launch { nodes.owner.discovered.collect { registry.mergeDiscovered(it) } }
        // A pinned shortcut follows its app's name and icon: Rename, Refresh icon, a new manifest.
        scope.launch {
            combine(registry.appsFlow, registry.iconRevisions) { apps, revisions -> apps to apps.map { listOf(it.id, it.name, it.themeColorHex, revisions[it.id]) } }
                .distinctUntilChangedBy { it.second }.drop(1)
                .collectLatest { (apps) -> withContext(Dispatchers.IO) { HomeShortcuts.update(context, apps) { IconDecoder.load(registry.iconFile(it)) } } }
        }
        // Each of their computers forgets this phone, while the owner's node can still tell it.
        nodes.onOwnerSigningOut = { push.ownerSigningOut(registry.discoveredApps) }
        nodes.onOwnerForgotten = {
            // As access ending closes a guest's app: one open as it goes closes first.
            router.openApp.value?.let { if (it.discovered && !it.isShared) router.openApp.value = null }
            registry.removeDiscovered()
            // What the owner's connectors said, and an invite being made, go with the owner.
            composer.value = null
            sharing.forget()
            pilotLight.ownerForgotten()
        }
        scope.launch { nodes.finishSignOut() }
        // Opening an app, from anywhere, clears its new dot. Closing one drops its Send feedback,
        // and ends a sign-in its Connect cover began; the lock, which leaves the app open, doesn't.
        scope.launch {
            router.openApp.collect { app ->
                app?.let { registry.markOpened(it.id) }
                pool.appClosed(open = app?.id)
                nodes.signInSurfaceGone()
            }
        }
        sharing.onUnpublished = guests::unpublished
        nodes.onSignInPage = router::offerSignInPage
        // A Tailscale page opened over Set up my computer, the sign-in or the Machines page,
        // brings the sheet back once it closes, at its new step, unless something else has
        // opened meanwhile. The router holds one sheet, so the page can't stack over it.
        scope.launch {
            var tabOverSetUp = false
            var previous: RootSheet? = null
            router.sheet.collect { sheet ->
                val tab = sheet is RootSheet.Login || sheet == RootSheet.Approve
                val wasTab = previous is RootSheet.Login || previous == RootSheet.Approve
                // The sign-in's page, gone before or after its tab opened, ends its wait; one a newer tap put in its place is that tap's.
                if ((previous as? RootSheet.Login)?.signIn == true && (sheet as? RootSheet.Login)?.signIn != true) nodes.signInPageGone()
                when {
                    tab -> tabOverSetUp = previous == RootSheet.SetUpComputer || wasTab && tabOverSetUp
                    sheet == null && wasTab && tabOverSetUp && router.openApp.value == null -> {
                        tabOverSetUp = false
                        router.present(RootSheet.SetUpComputer)
                    }
                    else -> tabOverSetUp = false
                }
                previous = sheet
            }
        }
        scope.launch {
            nodes.signInStage.collect { stage ->
                if (stage == NodeManager.SignInStage.None) router.signInEnded(tabOpen = openTab != null)
                connectBrowser(context, nodes.owner.state.value)
            }
        }
        // The sign-in page closes once the sign-in is over (see NodeState.endsSignIn).
        scope.launch {
            nodes.owner.state.collect { state ->
                connectBrowser(context, state)
                val sheet = router.sheet.value
                if (state.endsSignIn && sheet is RootSheet.Login) router.sheet.value = null
                // Android only: the Machines page is a Custom Tab over Ovenlight, so once the phone
                // is approved Ovenlight comes back rather than waiting for the tab to close.
                if (state == NodeState.Ready && sheet == RootSheet.Approve) router.sheet.value = null
            }
        }
        pool.stopCaptureWhenLocked()
        // Which apps can be shared follows the owner's computers: ask again once the connection is
        // up, whenever a computer comes or goes, and as discovery adds or drops the owner's apps.
        scope.launch {
            combine(nodes.ownerEnabled, nodes.owner.state, nodes.owner.status) { _, _, _ -> if (nodes.ownerIsConnected) nodes.ownersOnlineHosts else null }
                .distinctUntilChanged().collectLatest { if (it != null) refreshSharing(force = true) }
        }
        // A computer Pilot Light read on two app nodes before Sharing listed it shows once.
        scope.launch { sharing.machines.collectLatest { pilotLight.listed() } }
        scope.launch {
            registry.appsFlow.map { apps -> apps.filter { !it.isShared && it.discovered }.map { it.host }.toSet() }
                .distinctUntilChanged().drop(1).collectLatest { refreshSharing(force = true) }
        }
        // Closing the picker, whatever closes it, deletes its share. Not as its screen leaves: the lock takes that apart too.
        scope.launch {
            router.sheet.map { it == RootSheet.Share }.distinctUntilChanged().drop(1).collect { up -> if (!up) router.shareClosed(shareHandoff) }
        }
        scope.launch {
            merge(lock.isLocked, guests.notice, notificationPrompt, rating.shown, composer.filter { it == null }, router.openApp.filter { it == null }).collect { shareMayShow() }
        }
        // On the main thread, where ShareActivity writes a share, so a sweep can't delete one written meanwhile.
        scope.launch { shareHandoff.sweep() }
        // An app a link asked for while locked opens once Ovenlight unlocks.
        scope.launch { lock.isLocked.drop(1).collect { locked -> if (!locked) router.appsChanged(registry.apps) } }
        // And once WebView is ready, so a notification's page opens in it.
        scope.launch {
            WebViewSetup.state.first { it == WebViewSetup.State.Ready }
            router.appsChanged(registry.apps)
        }
        scope.launch {
            // Leftovers from apps removed while their web view was still closing.
            delay(5.seconds)
            registry.sweepUnusedDataStores()
            if (registry.readInFull && nodes.memberships.readInFull) {
                push.sweep(registry.apps, nodes.memberships.memberships)
                withContext(Dispatchers.IO) { pushKeys.slots()?.let(ledger::keep) }
            }
        }
    }

    /**
     * Connected to the browser while a sign-in or approval tab may come next, and not once the
     * sign-in is over (see [CustomTabs.connect]). From Connect my computer's tap on, since its
     * page opens the moment the node has it, and a tab opened before the browser answers goes
     * without the keep-alive.
     */
    private fun connectBrowser(context: Context, state: NodeState) {
        if (state is NodeState.NeedsLogin || state == NodeState.AwaitingApproval || nodes.signInPending) CustomTabs.connect(context)
        // Idle too, turned off or closed while away: a sign-in that carries on connects again at NeedsLogin.
        else if (state.endsSignIn || state == NodeState.Idle) CustomTabs.disconnect(context)
    }

    /** Ovenlight came to the front (see [AppLifecycle]). */
    private suspend fun didBecomeActive(context: Context) {
        // Apart, so the networks don't wait on it.
        scope.launch { mailbox.finishStaged() }
        // Again after a browser update ended the connection, which no state change follows.
        connectBrowser(context, nodes.owner.state.value)
        // A launch before the first unlock after a reboot couldn't read the saved lists.
        registry.reloadIfFailed()
        nodes.memberships.reloadIfFailed()
        TailnetCore.reportNetwork()
        // Before the looks that follow, whose answers register each app again.
        push.cameToFront()
        // Back from App info, say. Apart and off the main thread, since Android asks its package manager.
        scope.launch(Dispatchers.IO) { readUnusedAppPause(context) }
        nodes.didBecomeActive()
        scope.launch { guests.resumePending() }
        // Asks Play once a return while signed in to the owner's computers, or holding a purchase (see PilotLightStore.cameToFront).
        scope.launch { pilotLight.cameToFront() }
        askForNotifications()
        // Back from another app, the page on screen looks for its computer or brings a copy.
        pool.cameToFront()
        // Ovenlight looks for new apps each time it comes to the front, as a pull on the launcher does.
        launcherRefresh.cameToFront()
    }

    /**
     * New apps and each app's status, then the computers' sharing: coming to the front, and on a
     * pull, which asks the computers again however recent their last answer.
     */
    val launcherRefresh = LauncherRefresh(scope) { pulled ->
        if (pulled) {
            registry.reloadIfFailed()
            nodes.memberships.reloadIfFailed()
        }
        nodes.rediscover(pulled)
        // Nothing reaches an app until its node is connected.
        iconRefresh?.cancel()
        iconRefresh = scope.launch { registry.refreshAllMissingIcons { app -> nodes.node(app)?.state?.first { it == NodeState.Ready } != null } }
        refreshSharing(force = pulled)
    }

    /**
     * The owner's guests and shareable apps, for the menus. [force] asks even when the last answer
     * is recent, since a computer came or went since.
     */
    suspend fun refreshSharing(force: Boolean = false) {
        if (SharingFixture.isOn) return sharing.useFixture(SharingFixture.machines(registry.apps))
        if (!nodes.ownerIsConnected || registry.apps.none { !it.isShared && it.discovered }) return
        if (force) sharing.refresh(registry.apps) else sharing.refreshIfStale(registry.apps)
        // As the owner's computers answer: a purchase or a renewal reaches each of them.
        pilotLight.computersAnswered(registry.apps)
    }
}

/**
 * What the root presents: the open app over the launcher, and one sheet at a time. Links
 * (`ovenlight://open` and invites) land here, and show only once Ovenlight is
 * unlocked, since the lock covers everything. An app a link opens waits for the unlock, so its
 * page can't run under the lock.
 *
 * The open app and a sheet never show together, so anything that needs the other one closes it
 * first and waits until it's gone: the screens call [appDismissed] and [sheetDismissed] once
 * they have finished closing, after [openApp] or [sheet] is already null.
 */
class Router(
    private val isLocked: () -> Boolean = { false },
    /** The apps listed now, read as a link or notification goes, so one held for Send feedback can't open an app removed meanwhile. */
    private val apps: () -> List<WebApp> = { emptyList() },
    /** Until WebView is ready, a link waits as it does under the lock: no page can be made for it yet. */
    private val webViewReady: () -> Boolean = { true },
    /** Makes the app's page, so it loads while a screen closes before it opens. */
    private val prepare: (WebApp) -> Unit = {},
    /** Opens a page of the app's, as a notification's tap asks, from the app node it names (see [openNotification]). */
    private val openPage: (WebApp, String, node: String) -> Unit = { _, _, _ -> },
    private val now: () -> Long = SystemClock::elapsedRealtime,
    /** A sheet with work in it, which only a link's own hold lets go of. */
    private val holdsScreen: () -> Boolean = { false },
    /** `ovenlight://open?app=<name>` opens an app: debug builds only (see [handle]). */
    private val opensByName: Boolean = InviteLink.isDebugBuild,
) {
    val openApp = MutableStateFlow<WebApp?>(null)
    val sheet = MutableStateFlow<RootSheet?>(null)

    /** A share waiting for the person to choose where it goes (see [SharePicker]). */
    val shareItem = MutableStateFlow<ShareItem?>(null)

    /** The link a sheet with work in it holds back, the newest only. */
    var heldLink: (() -> Unit)? = null

    /** The sheet let go: a link it held goes, and this says whether one did. */
    fun holdEnded(): Boolean {
        val link = heldLink ?: return false
        heldLink = null
        link()
        return true
    }

    /**
     * Past the lock and in front: a share waiting shows its picker, or takes the place of the one
     * the picker shows. The sweep comes first, so a stale one never shows.
     */
    fun shareMayShow(handoff: ShareHandoff) {
        handoff.sweep()
        val item = handoff.read()
        // Its share has gone past its time, and nothing in the picker could send.
        if (item == null) {
            if (sheet.value == RootSheet.Share) sheet.value = null
            return
        }
        shareItem.value = item
        if (holdsScreen() || sheet.value == RootSheet.Share) return
        present(RootSheet.Share)
    }

    /**
     * [app] as listed in [apps] now, while the item still has a picker up and is still the one
     * waiting. [shareItem] alone says nothing of a picker closing, or of a new share that hasn't
     * reached the picker yet. An app removed while its computer was asked gets nothing.
     */
    fun mayStillSend(item: ShareItem, app: WebApp, apps: List<WebApp>, handoff: ShareHandoff): WebApp? {
        if (sheet.value != RootSheet.Share || shareItem.value != item || handoff.read() != item) return null
        return apps.firstOrNull { it.id == app.id }
    }

    /** The picker has closed: the item goes, sent or not. */
    fun shareClosed(handoff: ShareHandoff) {
        handoff.delete()
        shareItem.value = null
    }

    /** The app open, or opening behind a screen that closes first, whose page brings its own copy once it has loaded. */
    val openOrOpening: WebApp? get() = openApp.value ?: opening

    /**
     * The linked app, by name or by ID, that isn't listed yet (discovery may add it in a moment),
     * or that waits for Ovenlight to unlock.
     */
    private var pending: ((WebApp) -> Boolean)? = null

    /** A tapped notification's host and the page it names from its app node, for the app [pending] waits for: it waits [LINK_WAIT_MILLIS] from the tap, and only while its app stays listed. */
    private var pendingPage: TappedPage? = null

    /** A tapped notification's app and page while Send feedback holds it back ([notification]). */
    private var heldPage: TappedPage? = null

    /** A tapped notification's host, the page it names and the app node it's from ([AppPage.open]). */
    private data class TappedPage(val host: String, val path: String?, val node: String?)

    /** When [pending] could first open, with Ovenlight unlocked: it waits [LINK_WAIT_MILLIS] from then. */
    private var waitingSince: Long? = null

    /** True from the moment the app or a sheet shows until it has finished closing. */
    private var appOnScreen = false
    private var sheetOnScreen = false

    /** Work waiting for the app and the sheet to be gone. */
    private val whenClear = mutableListOf<() -> Unit>()

    /** The app [open] has made the page of while a screen closes before it. */
    private var opening: WebApp? = null

    private val isClear: Boolean
        get() = openApp.value == null && sheet.value == null && !appOnScreen && !sheetOnScreen

    /**
     * Opens an app, closing any sheet first, while its page starts loading. An open app swaps
     * for it at once, and a sign-in or Machines tab over it, the only sheet an open app can have,
     * closes.
     */
    fun open(app: WebApp) {
        if (openApp.value != null || sheet.value == null && !sheetOnScreen) {
            showNext = null
            sheet.value = null
            openApp.value = app
            return
        }
        prepare(app)
        opening = app
        sheet.value = null
        showWhenClear {
            opening = null
            openApp.value = app
        }
    }

    /** Whether the join screen shows this invite. */
    fun showsInvite(key: JoinKey): Boolean = (sheet.value as? RootSheet.Join)?.request?.invite?.getOrNull()?.let { JoinKey(it) } == key

    /** Shows a sheet, closing the open app first. */
    fun present(sheet: RootSheet) {
        opening = null
        if (openApp.value == null && !appOnScreen) {
            showNext = null
            this.sheet.value = sheet
            return
        }
        openApp.value = null
        showWhenClear { this.sheet.value = sheet }
    }

    /**
     * Connect my computer's sign-in page ([NodeManager.onSignInPage]) opens over the screen it was
     * tapped on, the welcome, Set up my computer or an app's Connect cover, and over nothing else.
     * Over an app it is a tab, with the app beneath, as the cover's own sign-in is.
     */
    fun offerSignInPage(url: URI): Boolean {
        val sheet = sheet.value
        val page = RootSheet.Login(url, signIn = true)
        return when {
            openApp.value != null -> (sheet == null).also { if (it) presentTab(page) }
            sheet == null || sheet == RootSheet.SetUpComputer -> true.also { present(page) }
            else -> false
        }
    }

    /**
     * A tab's page after the wait for the browser: still the sheet up, and for Connect my
     * computer's sign-in, its attempt not ended meanwhile ([signInPending]), by Cancel say.
     */
    fun stillWanted(page: RootSheet, signInPending: Boolean): Boolean =
        sheet.value?.id == page.id && (page !is RootSheet.Login || !page.signIn || signInPending)

    /** The app or sheet to show next, once all have closed. The last one asked for wins, and it goes before anything in [whenClear]. */
    private var showNext: (() -> Unit)? = null

    private fun showWhenClear(show: () -> Unit) {
        if (isClear) {
            showNext = null
            show()
        } else {
            showNext = show
        }
    }

    /**
     * Shows the sign-in or Machines page from inside an open app, which stays open beneath it:
     * those pages are a Custom Tab, not a screen over the app.
     */
    fun presentTab(sheet: RootSheet) {
        check(!sheet.isScreen)
        this.sheet.value = sheet
    }

    /** Runs [action] now if nothing is presented, otherwise once it has all closed. */
    fun afterClear(action: () -> Unit) {
        if (isClear) action() else whenClear += action
    }

    fun appAppeared() {
        appOnScreen = true
    }

    fun sheetAppeared() {
        sheetOnScreen = true
    }

    /** Connect my computer's sign-in is over: its page, unless already open in a tab ([tabOpen]), no longer opens. */
    fun signInEnded(tabOpen: Boolean) {
        if (!tabOpen && (sheet.value as? RootSheet.Login)?.signIn == true) sheet.value = null
    }

    /** Both may also come when one item replaces another; the new one is still up then. */
    fun appDismissed() {
        if (openApp.value == null) appOnScreen = false
        drain()
    }

    fun sheetDismissed() {
        if (sheet.value == null) sheetOnScreen = false
        drain()
    }

    /** The app or sheet comes first, and what it covers keeps the rest waiting for the next time everything's closed. */
    private fun drain() {
        if (!isClear) return
        showNext?.let { show ->
            showNext = null
            show()
        }
        while (isClear && whenClear.isNotEmpty()) whenClear.removeAt(0)()
    }

    /**
     * A link, whichever way it arrived: an invite, a home screen shortcut's
     * `ovenlight://open?id=<app ID>` (Android only, since names can change), or in a debug build
     * `ovenlight://open?app=<name>`. Any app can send these links, and a name is easy to guess.
     */
    fun handle(url: URI) {
        if (InviteLink.isInvite(url)) {
            dropWaitingApp()
            present(RootSheet.Join(JoinRequest(url)))
            return
        }
        if (url.scheme?.lowercase() != InviteLink.scheme || url.host?.lowercase() != "open") return
        // The first item's value, decoded as iOS's URLComponents decodes query items.
        val items = url.rawQuery?.split('&')?.map { it.split('=', limit = 2) } ?: return
        fun item(key: String) = items.firstOrNull { removingPercentEncoding(it[0]) == key }?.getOrNull(1)?.let(::removingPercentEncoding)
        val id = item("id")
        val name = item("app")?.takeIf { opensByName }
        val wanted: (WebApp) -> Boolean = when {
            id != null -> { app -> app.id.toString() == id }
            name != null -> { app -> sameName(app.name, name) }
            // A link that opens nothing changes nothing: a notification's app still opens at its page.
            else -> return
        }
        pendingPage = null
        waitingSince = null
        pending = wanted
        appsChanged(apps())
    }

    /**
     * The registry's apps changed: an open app no longer listed closes (a starter whose claim
     * failed for good), and one opening behind a closing screen no longer opens, since either
     * would be a blank page with no way out.
     */
    fun closeIfGone(apps: List<WebApp>) {
        openApp.value?.let { open -> if (apps.none { it.id == open.id }) openApp.value = null }
        val app = opening ?: return
        if (apps.any { it.id == app.id }) return
        opening = null
        showNext = null
    }

    /** Also called on unlock, for an app a link asked for while locked. */
    fun appsChanged(apps: List<WebApp>) {
        // A tapped notification whose app left the list opens nothing, even when it comes back.
        fun listed(host: String) = apps.any { Discovery.normalizedHost(it.host) == host }
        if (heldPage?.let { listed(it.host) } == false) heldPage = null
        if (pendingPage?.let { listed(it.host) } == false) {
            pending = null
            pendingPage = null
        }
        if (isLocked() || !webViewReady()) return
        val wanted = pending ?: return
        val since = waitingSince ?: now().also { waitingSince = it }
        if (now() - since > LINK_WAIT_MILLIS) {
            pending = null
            pendingPage = null
            return
        }
        val app = apps.firstOrNull(wanted) ?: return
        pending = null
        pendingPage?.let { tapped -> page(tapped.path, app)?.let { url -> tapped.node?.let { openPage(app, url, it) } } }
        pendingPage = null
        open(app)
    }

    /** [openNotification], to run now or once Send feedback lets it ([heldLink]), with the page as it is then. */
    fun notification(host: String, path: String?, node: String?): () -> Unit {
        heldPage = TappedPage(Discovery.normalizedHost(host), path, node)
        return { heldPage?.let { heldPage = null; openNotification(it.host, it.path, it.node) } }
    }

    /**
     * The key of [host] was renewed or went: a tapped notification for it, not open yet, opens at its app's start page. With
     * [gone], its app forgotten, it opens nothing.
     */
    fun forgetPage(host: String, gone: Boolean) {
        val host = Discovery.normalizedHost(host)
        val left = TappedPage(host, null, null).takeUnless { gone }
        if (heldPage?.host == host) heldPage = left
        if (pendingPage?.host == host) {
            pendingPage = left
            if (gone) pending = null
        }
    }

    /** A tapped notification: its app, at the page it names from the app node [node], once Ovenlight is unlocked. */
    fun openNotification(host: String, path: String?, node: String?) {
        val host = Discovery.normalizedHost(host)
        val apps = this.apps()
        if (apps.none { Discovery.normalizedHost(it.host) == host }) return
        pending = { Discovery.normalizedHost(it.host) == host }
        pendingPage = TappedPage(host, path, node)
        waitingSince = now()
        appsChanged(apps)
    }

    /**
     * A tapped Offline Alert or all-clear: Pilot Light's screen, shown once Ovenlight is unlocked,
     * as the lock covers every sheet.
     */
    fun openPilotLight() {
        dropWaitingApp()
        present(RootSheet.Settings(SettingsPage.PilotLight))
    }

    /** A tapped or linked app still waiting opens no longer, for a later tap or link: the newest wins. */
    private fun dropWaitingApp() {
        pending = null
        pendingPage = null
    }

    companion object {
        /**
         * How long a link waits for its app to be listed, from when it could first open: a node's
         * start and first look on a slow network. One listed later doesn't open over whatever is up.
         */
        const val LINK_WAIT_MILLIS = 60_000L

        /** A page of the app a notification names: a path on the app's own host, never another site. */
        fun page(path: String?, app: WebApp): String? {
            if (path == null || !path.startsWith("/") || path.startsWith("//") || '\\' in path) return null
            val start = app.startURL
            val url = runCatching { start.resolve(URI(path)) }.getOrNull() ?: return null
            return url.takeIf { it.scheme == start.scheme && it.host == start.host && it.port == start.port }?.toString()
        }
    }
}

/**
 * Names compared as iOS's localizedCaseInsensitiveCompare does, with the phone's own ICU:
 * composed the same way, case folded and with width and compatibility forms set aside, so
 * "Café" written either way, "Straße" and "STRASSE", and "ｃｏａｃｈ" and "coach" match.
 */
internal fun sameName(a: String, b: String): Boolean {
    val fold = Normalizer2.getNFKCCasefoldInstance()
    return fold.normalize(a) == fold.normalize(b)
}

/** The sheets the root presents. */
sealed class RootSheet {
    abstract val id: String

    /**
     * Shown as a screen over the launcher by RootView. Add App is a dialog, and the sign-in and
     * Machines pages show in a Custom Tab (see MainActivity).
     */
    val isScreen: Boolean get() = this is Settings || this is Join || this is Sharing || this is People || this is Share || this is SetUpComputer || this is ShareSetUp

    /** Where the setup starts on a computer, and what the phone sees of it. */
    data object SetUpComputer : RootSheet() {
        override val id: String get() = "set up computer"
    }

    /** Share, for an app that isn't shareable yet: the command that sets it up on its computer. */
    data class ShareSetUp(val appName: String, val slug: String) : RootSheet() {
        override val id: String get() = "share set up $slug"
    }

    companion object {
        private const val SAVED = "screen"

        /**
         * Keeps the screens that come back after process death in the activity's [state]: those
         * whose words are all they hold, opened while someone goes to a computer and back.
         */
        fun save(sheet: RootSheet?, state: Bundle) {
            when (sheet) {
                SetUpComputer -> state.putStringArray(SAVED, emptyArray())
                is ShareSetUp -> state.putStringArray(SAVED, arrayOf(sheet.appName, sheet.slug))
                else -> Unit
            }
        }

        /** What [save] kept. */
        fun restored(state: Bundle?): RootSheet? = state?.getStringArray(SAVED)?.let { if (it.size == 2) ShareSetUp(it[0], it[1]) else SetUpComputer }
    }

    /** An invite link, or the Join with Invite entry. */
    data class Join(val request: JoinRequest) : RootSheet() {
        override val id: String get() = "join ${request.id}"
    }

    /** Tailscale's sign-in page for the owner's node, [signIn] when Connect my computer's sign-in opened it ([NodeManager.onSignInPage]). */
    data class Login(val url: URI, val signIn: Boolean = false) : RootSheet() {
        override val id: String get() = "login $url"
    }

    /** Tailscale's Machines page, where the owner approves this phone. */
    data object Approve : RootSheet() {
        override val id: String get() = "approve"
    }

    /** The owner's People & Sharing, holding where in it the person is, so the lock keeps that too. */
    class Sharing : RootSheet() {
        val place = SharingPlace(SharingPage.List)
        override val id: String get() = "sharing"
    }

    data object AddApp : RootSheet() {
        override val id: String get() = "add"
    }

    /**
     * Settings, holding whether Acknowledgements or Pilot Light is open over it, so the lock
     * keeps that too. The launcher's Pilot Light card opens Pilot Light alone ([first]).
     */
    class Settings(first: SettingsPage = SettingsPage.List) : RootSheet() {
        val pages = mutableStateListOf(first)

        /** The sheet open on Pilot Light, kept for the same reason. */
        val pilotLightSheet = mutableStateOf<PilotLightSheet?>(null)
        override val id: String get() = "settings"
    }

    /** Where a share goes ([Router.shareItem]). */
    data object Share : RootSheet() {
        override val id: String get() = "share"
    }

    /** One app's people, from its menu, holding the pages opened from there as [Sharing] does. */
    data class People(val machineID: String, val slug: String) : RootSheet() {
        val place = SharingPlace(SharingPage.App(machineID, slug))
        override val id: String get() = "people $machineID $slug"
    }
}

/**
 * The launcher, with the open app over it and one screen at a time over both (iOS's RootView).
 * While locked, none of it is composed: the activity shows only the lock screen.
 */
@Composable
fun RootView(model: AppModel) {
    val active by DebugLaunch.active.collectAsState()
    if (active) return DebugLaunch.Content()
    Box(Modifier.fillMaxSize()) {
        LauncherView(model)
        AppLayer(model)
        ScreenLayer(model)
        DialogLayer(model)
        InviteComposerLayer(model)
    }
}

/** Where each app's icon sits on the launcher, in the root's pixels, for its open app to grow from and shrink back into. */
internal val launcherIcons = mutableMapOf<UUID, Offset>()

internal const val APP_ZOOM_MILLIS = 300


/**
 * The open app over the launcher, growing from its icon and shrinking back into it (the
 * screen's center for an app not on the launcher). It fades only while small, quickly, so the
 * page and the launcher never show through each other. It reports when it has appeared and once
 * it has finished closing, as the screens do (see [ScreenLayer]).
 */
@Composable
private fun AppLayer(model: AppModel) {
    val router = model.router
    val open by router.openApp.collectAsState()
    var last by remember { mutableStateOf<WebApp?>(null) }
    if (open != null) last = open
    // An app closed while the lock kept this layer out of composition never ran its own dismissal.
    LaunchedEffect(Unit) { if (router.openApp.value == null) router.appDismissed() }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val origin = (open ?: last)?.let { launcherIcons[it.id] }
            // An icon scrolled out of sight gives the nearest point on screen.
            ?.let { TransformOrigin((it.x / constraints.maxWidth).coerceIn(0f, 1f), (it.y / constraints.maxHeight).coerceIn(0f, 1f)) } ?: TransformOrigin.Center
        val zoom = tween<Float>(APP_ZOOM_MILLIS, easing = FastOutSlowInEasing)
        AnimatedVisibility(
            visible = open != null,
            enter = scaleIn(zoom, initialScale = 0.2f, transformOrigin = origin) + fadeIn(tween(90)),
            exit = scaleOut(zoom, targetScale = 0.2f, transformOrigin = origin) + fadeOut(tween(120, delayMillis = APP_ZOOM_MILLIS - 120)),
        ) {
            val shown = open ?: last ?: return@AnimatedVisibility
            // Nothing of the launcher beneath takes a touch, even where the app draws nothing of its own.
            Box(Modifier.fillMaxSize().pointerInput(Unit) {}) {
                key(shown.id) {
                    DisposableEffect(Unit) {
                        router.appAppeared()
                        onDispose { router.appDismissed() }
                    }
                    AppHostView(model, shown, origin, onClose = { if (router.openApp.value?.id == shown.id) router.openApp.value = null })
                }
            }
        }
    }
}

/**
 * The router's screens, one at a time, sliding in from the end. Each reports when it has
 * appeared and once it has finished closing, which the router waits for before showing what
 * comes next.
 */
@Composable
private fun ScreenLayer(model: AppModel) {
    val router = model.router
    val sheet by router.sheet.collectAsState()
    val screen = sheet?.takeIf { it.isScreen }
    var last by remember { mutableStateOf<RootSheet?>(null) }
    if (screen != null) last = screen
    // A screen closed while the lock kept this layer out of composition never ran its own
    // dismissal, which the router would wait on for good.
    LaunchedEffect(Unit) { if (router.sheet.value == null) router.sheetDismissed() }
    val shownState = rememberScreenShown(screen != null)
    rememberTransition(shownState, label = "screen").AnimatedVisibility(
        visible = { it },
        // No fade: as Android's own screens do, the screen slides over what Back reveals.
        enter = slideInHorizontally(screenTween()) { it },
        exit = slideOutHorizontally(screenTween()) { it },
    ) {
        val shown = screen ?: last ?: return@AnimatedVisibility
        val close = { if (router.sheet.value?.id == shown.id) router.sheet.value = null }
        key(shown.id) {
            DisposableEffect(Unit) {
                router.sheetAppeared()
                onDispose { router.sheetDismissed() }
            }
            ScreenBack(shownState, shown = screen != null, back = close)
            when (shown) {
                is RootSheet.Settings -> SettingsView(model, shown.pages, shown.pilotLightSheet, onClose = close)
                is RootSheet.Join -> JoinFlowView(model, shown.request, onClose = close)
                is RootSheet.Sharing -> SharingView(model, shown.place, onClose = close)
                is RootSheet.People -> SharingView(model, shown.place, onClose = close)
                RootSheet.Share -> SharePicker(model, onClose = close)
                RootSheet.SetUpComputer -> SetUpComputerView(model, onClose = close)
                is RootSheet.ShareSetUp -> ShareSetUpScreen(shown.appName, shown.slug, onClose = close)
                else -> Unit
            }
        }
    }
}

/**
 * The router's Add App, a dialog over the launcher that reports when it shows and goes as the
 * screens do, and the guests' notices: "No longer shared with you" once each time a share ends,
 * and why a join failed with its screen closed.
 */
@Composable
private fun DialogLayer(model: AppModel) {
    val router = model.router
    val sheet by router.sheet.collectAsState()
    if (sheet == RootSheet.AddApp) {
        DisposableEffect(Unit) {
            router.sheetAppeared()
            onDispose { router.sheetDismissed() }
        }
        AddAppView(model, onClose = { if (router.sheet.value == RootSheet.AddApp) router.sheet.value = null })
    }
    val context = LocalContext.current
    val prompt = model.notificationPrompt.collectAsState().value
    val rating = model.rating.shown.collectAsState().value
    val shown = model.guests.notice.collectAsState().value
    val shareFailure = model.pool.shareFailure.collectAsState().value
    // One dialog at a time, in this order, as one app's close can queue all of them: the others wait their turn.
    when {
        shareFailure != null -> {
            val done = { model.pool.shareFailure.value = null }
            CoversPage()
            AlertDialog(
                onDismissRequest = done,
                text = { DialogText(shareFailure) },
                confirmButton = { TextButton(onClick = done) { Text(stringResource(R.string.ok)) } },
            )
        }
        shown != null -> {
            val done = {
                model.guests.notice.value = null
                model.guests.showWaitingNotice()
            }
            CoversPage()
            // A dialog of its own for each notice, which TalkBack says as it opens.
            key(shown.id) {
                AlertDialog(
                    onDismissRequest = done,
                    title = { Text(shown.title) },
                    text = { DialogText(shown.message) },
                    confirmButton = {
                        // A join waiting for another name brings its screen back to the name field,
                        // and a notice waiting shows once that closes.
                        val invite = shown.invite
                        if (invite != null) {
                            TextButton(onClick = {
                                router.present(RootSheet.Join(JoinRequest(Result.success(invite))))
                                done()
                            }) { Text(ConnectionCopy.chooseName) }
                        } else {
                            TextButton(onClick = done) { Text(stringResource(R.string.ok)) }
                        }
                    },
                    dismissButton = shown.invite?.let { { TextButton(onClick = done) { Text(stringResource(R.string.not_now)) } } },
                )
            }
        }
        prompt != null -> {
            CoversPage()
            AlertDialog(
                onDismissRequest = model::notificationPromptDismissed,
                text = { DialogText(prompt) },
                dismissButton = { TextButton(onClick = model::notificationPromptDismissed) { Text(stringResource(R.string.not_now)) } },
                confirmButton = {
                    TextButton(onClick = {
                        model.notificationPromptAnswered()
                        if (Build.VERSION.SDK_INT >= 33) RuntimePermissions.request(context, listOf(Manifest.permission.POST_NOTIFICATIONS)) { model.notificationsChanged() }
                    }) { Text(stringResource(R.string.continue_button)) }
                },
            )
        }
        rating -> RatingDialog(answered = model.rating::answered)
    }
    // After a purchase, Android's own question, before Pilot Light's test notification, as the iPhone asks.
    val pilotLightQuestion by model.pilotLight.notificationQuestion.collectAsState()
    LaunchedEffect(pilotLightQuestion) {
        if (pilotLightQuestion == null) return@LaunchedEffect
        // Asked only where Android needs a yes (see notificationsAllowed).
        if (Build.VERSION.SDK_INT < 33) return@LaunchedEffect model.pilotLight.notificationsAnswered(true)
        // Android's question counts as Ovenlight's: its own line, which a reply may have queued meanwhile, won't follow.
        model.push.asked()
        RuntimePermissions.request(context, listOf(Manifest.permission.POST_NOTIFICATIONS)) { allowed ->
            model.notificationsChanged()
            model.pilotLight.notificationsAnswered(allowed)
        }
    }
}
