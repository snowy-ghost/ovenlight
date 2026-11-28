package com.snowyghost.ovenlight

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.net.URI
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What the launcher shows and what its controls do, made from the model each time it changes
 * (see [LauncherView]), so tests can give it their own.
 */
data class LauncherState(
    val apps: List<WebApp> = emptyList(),
    val ownerEnabled: Boolean = false,
    /** The owner's node, Idle while Ovenlight isn't set up for their own computers. */
    val ownerState: NodeState = NodeState.Idle,
    /** The owner's node's last status, null before it runs. */
    val ownerStatus: TailnetStatus? = null,
    /** This phone as the owner's tailnet lists it, for the approval card. */
    val deviceName: String = "",
    /** The owner was connected before and didn't sign out, so a sign-in card means theirs ended. */
    val signedInBefore: Boolean = false,
    /** The phone has no network (see [TailnetCore.online]). */
    val phoneOffline: Boolean = false,
    /** Where Connect my computer's sign-in has got to ([NodeManager.signIn]). */
    val signInStage: NodeManager.SignInStage = NodeManager.SignInStage.None,
    /** Owner mode was on before Connect my computer ([NodeManager.ownerWasEnabled]). */
    val ownerWasEnabled: Boolean = false,
    /** The owner's node has looked for apps once ready, whatever came back ([MembershipNode.looked]). */
    val ownerLooked: Boolean = false,
    val memberships: List<Membership> = emptyList(),
    /** Invites being accepted this session. */
    val phases: Map<JoinKey, JoinPhase> = emptyMap(),
    /** What accepting an invite would do, as the join screen asks ([GuestManager.preflight]). */
    val preflight: (InviteLink) -> Preflight = { Preflight.Ready },
    /** Apps whose tile says their computer is offline. */
    val offline: Set<UUID> = emptySet(),
    /** When the Keep Warm copy each offline app opens as was made. */
    val copies: Map<UUID, Instant> = emptyMap(),
    /** Goes up with each icon saved, so a refreshed icon redraws. */
    val iconRevisions: Map<UUID, Int> = emptyMap(),
    /** A screen or an open app covers the launcher: nothing in it takes keyboard focus or TalkBack's. */
    val covered: Boolean = false,
    val icon: (WebApp) -> Bitmap? = { null },
    val lock: () -> Unit = {},
    val present: (RootSheet) -> Unit = {},
    val open: (WebApp) -> Unit = {},
    /** Try again, after the owner's node failed. */
    val retry: () -> Unit = {},
    /** Connect my computer, or Try again: owner mode on, then Tailscale's sign-in page as soon as it can open ([NodeManager.signIn]). */
    val signIn: () -> Unit = {},
    /** Cancel, or Join with invite, while [signIn] waits: undoes what it turned on ([NodeManager.cancelSignIn]). */
    val cancelSignIn: () -> Unit = {},
    /** Undoes [signIn] before a sign-in, as Settings' Stop using my own computers does. */
    val stopOwner: () -> Unit = {},
    /** Signs out of the owner's account, waiting for this phone's approval or signed in, back to the Connect card ([NodeManager.useDifferentAccount]). */
    val useDifferentAccount: () -> Unit = {},
    val move: (UUID, Int) -> Unit = { _, _ -> },
    val rename: (UUID, String) -> Unit = { _, _ -> },
    val refreshIcon: (UUID) -> Unit = {},
    /** Pins an app to the phone's home screen; null where the launcher can't. */
    val addToHomeScreen: ((WebApp) -> Unit)? = null,
    val clearData: (UUID) -> Unit = {},
    val remove: (UUID) -> Unit = {},
    /** Leaves a guest membership: its apps, their data and its node. */
    val leave: (String) -> Unit = {},
    val problemReport: (WebApp) -> MailDraft? = { null },
    /** The connector's view of one of the owner's apps (see [OwnerSharing.info]), for its menu's Share and People. */
    val sharing: (WebApp) -> Pair<OwnerSharing.Machine, AdminApp>? = { null },
    /** A menu opened: its People count and Share come up to date. */
    val refreshSharing: () -> Unit = {},
    /** A pull to refresh is under way ([LauncherRefresh]). */
    val refreshing: Boolean = false,
    /** Pulled down: looks for apps again and rereads their status ([LauncherRefresh.pull]). */
    val refresh: () -> Unit = {},
    val share: (OwnerSharing.Machine, AdminApp) -> Unit = { _, _ -> },
    /** The Pilot Light card's line, while it's due (see [PilotLightStore.cardDue]). */
    val pilotLightCard: String? = null,
    val pilotLightCardShown: () -> Unit = {},
    val closePilotLightCard: () -> Unit = {},
    /** This phone's purchase renews, which the sign-out questions say ([PilotLightStore.renewsHere]). */
    val pilotLightRenews: Boolean = false,
    /** This account's subscription is paused or on hold, which the sign-out questions say too ([PilotLightStore.onHold]). */
    val pilotLightOnHold: Boolean = false,
) {
    val signInPending: Boolean get() = signInStage != NodeManager.SignInStage.None

    /** Nothing saved yet: the welcome, in place of the grid, and through Connect my computer's sign-in from it. */
    val showsWelcome: Boolean get() = apps.isEmpty() && memberships.isEmpty() && (!ownerEnabled || signInPending && !ownerWasEnabled)

    /** The owner's card above the grid ([OwnerEmptyState.of]), none while the welcome stays up through Connect my computer's sign-in. */
    val ownerCard: OwnerEmptyState?
        get() = when {
            signInPending && !ownerWasEnabled -> null
            // A sign-in control took before its netmap, waited on: the Connect card, busy.
            signInPending && ownerState.landed -> OwnerEmptyState.Connect(null)
            else -> OwnerEmptyState.of(ownerEnabled, ownerState, ownerHasAccount, ownerLockedOut, apps, ownerLooked)
        }

    /** The owner's node is signed in to an account, or was before and is coming back ([NodeManager.ownerHasNoAccount]). */
    val ownerHasAccount: Boolean get() = ownerStatus?.account != null || signedInBefore

    /** Join with invite, which ends a sign-in under way first. */
    fun join() {
        cancelSignIn()
        present(RootSheet.Join(JoinRequest()))
    }

    /** Apps found on the owner's computers, which [stopOwner] removes. */
    val hasFoundApps: Boolean get() = apps.any { !it.isShared && it.discovered }

    /** [stopOwner] would leave nothing saved, so the welcome comes back. */
    val stoppingOwnerShowsWelcome: Boolean get() = memberships.isEmpty() && apps.all { !it.isShared && it.discovered }

    /** People & Sharing, for an owner who is connected and whose connectors Ovenlight found. */
    val showsSharing: Boolean get() = ownerEnabled && ownerState == NodeState.Ready && apps.any { !it.isShared && it.discovered }

    /** Tailnet Lock keeps the owner's node out ([TailnetStatus.isLockedOut]), so no app of theirs can show. */
    val ownerLockedOut: Boolean get() = ownerStatus?.isLockedOut == true

    val pendingInvites: List<InviteLink> get() = memberships.flatMap { m -> m.pendingClaims.map { it.invite } }

    /** The app a pending invite is for when the phone already holds it, by the join screen's [preflight]. */
    fun heldApp(invite: InviteLink): WebApp? = (preflight(invite) as? Preflight.AlreadyAdded)?.app

    companion object {
        /** [covered]: under a screen or an open app, as the iPhone's sheets and app keep its launcher unsaid (`LauncherView.statusSaid`). */
        fun covered(sheet: RootSheet?, openApp: WebApp?): Boolean = sheet?.isScreen == true || openApp != null
    }
}

/**
 * The launcher's looks for apps and their status, one at a time. [work] is told whether a pull
 * started it, which does more than coming to the front does. Coming to the front during a look
 * starts none and waits for it, and so does a pull during a pull's. A pull during any other look
 * waits for it, then does its own. A pull's indicator goes when its look ends or at
 * [LIMIT_MILLIS], whichever comes first, and the look goes on.
 */
class LauncherRefresh(private val scope: CoroutineScope, private val work: suspend (pulled: Boolean) -> Unit) {
    private val mutableRefreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = mutableRefreshing

    /** The latest look, run or waiting its turn, and whether a pull asked for it. */
    private var running: Job? = null
    private var runningPulled = false

    fun pull() {
        if (mutableRefreshing.value) return
        mutableRefreshing.value = true
        val look = running?.takeIf { runningPulled } ?: start(pulled = true)
        scope.launch {
            withTimeoutOrNull(LIMIT_MILLIS) { look.join() }
            mutableRefreshing.value = false
        }
    }

    suspend fun cameToFront() = (running ?: start(pulled = false)).join()

    private fun start(pulled: Boolean): Job {
        val before = running
        lateinit var look: Job
        look = scope.launch(start = CoroutineStart.LAZY) {
            try {
                before?.join()
                work(pulled)
            } finally {
                if (running === look) running = null
            }
        }
        running = look
        runningPulled = pulled
        look.start()
        return look
    }

    companion object {
        const val LIMIT_MILLIS = 5_000L
    }
}

/** The home screen of apps (LauncherView.swift), from the model. */
@Composable
fun LauncherView(model: AppModel) {
    val nodes = model.nodes
    val registry = model.registry
    val context = LocalContext.current
    val apps by registry.appsFlow.collectAsState()
    val ownerEnabled by nodes.ownerEnabled.collectAsState()
    val ownerState by nodes.owner.state.collectAsState()
    val ownerStatus by nodes.owner.status.collectAsState()
    val ownerAnswers by nodes.owner.answers.collectAsState()
    val ownerLooked by nodes.owner.looked.collectAsState()
    val signInStage by nodes.signInStage.collectAsState()
    val refreshing by model.launcherRefresh.refreshing.collectAsState()
    val online by TailnetCore.online.collectAsState()
    val guestNodes by nodes.guests.collectAsState()
    // Each node's state and answers, so a tile dims or brightens as its computer comes and goes.
    val guestStates = guestNodes.values.map { node -> key(node.id) { node.state.collectAsState().value to node.answers.collectAsState().value } }
    val memberships by nodes.memberships.membershipsFlow.collectAsState()
    val phases by model.guests.phases.collectAsState()
    val iconRevisions by registry.iconRevisions.collectAsState()
    val sheet by model.router.sheet.collectAsState()
    val openApp by model.router.openApp.collectAsState()
    // The menus' Share and People follow what the connectors report.
    val machines by model.sharing.machines.collectAsState()
    val pilotLightDue by model.pilotLight.cardDue.collectAsState()
    val pilotLightComputers by model.pilotLight.computerStates.collectAsState()
    // Read in every recomposition, as Settings does, since the grace window moves with the clock.
    // Reading Play's answers recomposes the launcher when they change. A held or paused
    // subscription covers nothing, so the card shows what was missed and leads to the line to resume it.
    model.pilotLight.purchase.collectAsState().value
    val pilotLightOnHold by model.pilotLight.onHold.collectAsState()
    val pilotLightCard = if (!ownerEnabled || !pilotLightDue || model.pilotLight.coverage() != Coverage.None) null else {
        PilotLightCard.line(pilotLightComputers) { slug, host -> machines.firstOrNull { host in it.hosts }?.apps?.firstOrNull { it.slug == slug }?.name ?: slug }
    }
    val offline = remember(apps, ownerState, ownerStatus, ownerAnswers, guestStates, online) {
        apps.filter { nodes.isOffline(it, phoneOnline = online) }.map { it.id }.toSet()
    }
    val copiesStamped by nodes.copiesStamped.collectAsState()
    // Read only for offline tiles, and again once the copies' dates are read at launch.
    val copies = remember(apps, offline, copiesStamped) { apps.filter { it.id in offline }.mapNotNull { app -> nodes.copyMade(app)?.let { app.id to it } }.toMap() }
    val scope = model.scope
    val haptics = LocalHapticFeedback.current
    val canPin = remember { HomeShortcuts.isSupported(context) }
    LauncherView(
        LauncherState(
            apps = apps,
            ownerEnabled = ownerEnabled,
            // The owner's own connection only once they set Ovenlight up for their computers.
            ownerState = if (ownerEnabled || ownerState.isStuck) ownerState else NodeState.Idle,
            ownerStatus = ownerStatus,
            deviceName = NodeManager.deviceName(ownerStatus, nodes.hostName),
            signedInBefore = nodes.owner.magicDNSSuffixSeen != null,
            phoneOffline = !online,
            signInStage = signInStage,
            ownerWasEnabled = nodes.ownerWasEnabled,
            ownerLooked = ownerLooked,
            memberships = memberships,
            phases = phases,
            // The join screen's question (JoinFlowView), so the banner and the screen agree on an app already here.
            preflight = remember(apps, memberships, ownerEnabled, ownerStatus) { { invite: InviteLink -> model.guests.preflight(invite) } },
            offline = offline,
            copies = copies,
            iconRevisions = iconRevisions,
            covered = LauncherState.covered(sheet, openApp),
            icon = { IconDecoder.load(registry.iconFile(it)) },
            lock = model.lock::lock,
            present = model.router::present,
            open = model.router::open,
            retry = { scope.launch { nodes.restart() } },
            signIn = nodes::signIn,
            cancelSignIn = nodes::cancelSignIn,
            stopOwner = { scope.launch { nodes.disableOwner() } },
            useDifferentAccount = { scope.launch { nodes.useDifferentAccount() } },
            move = registry::move,
            rename = registry::rename,
            refreshIcon = { scope.launch { haptics.performHapticFeedback(if (registry.refreshMetadata(it, refetchIcon = true)) HapticFeedbackType.Confirm else HapticFeedbackType.Reject) } },
            addToHomeScreen = { app: WebApp -> HomeShortcuts.request(context, app, IconDecoder.load(registry.iconFile(app))) }.takeIf { canPin },
            clearData = { scope.launch { registry.clearData(it) } },
            remove = { id -> scope.launch { registry.apps.firstOrNull { it.id == id }?.let { model.guests.remove(it) } } },
            leave = { scope.launch { model.guests.leave(it) } },
            problemReport = { app -> MailDraft.problemReport(context, nodes, model.pool, app) },
            sharing = remember(machines) { { app: WebApp -> model.sharing.info(app) } },
            refreshSharing = { scope.launch { model.refreshSharing() } },
            refreshing = refreshing,
            refresh = model.launcherRefresh::pull,
            share = { machine, app -> model.composer.value = InviteComposer(machine, app) },
            pilotLightCard = pilotLightCard,
            pilotLightCardShown = model.pilotLight::cardShown,
            closePilotLightCard = model.pilotLight::cardClosed,
            pilotLightRenews = model.pilotLight.renewsHere,
            pilotLightOnHold = pilotLightOnHold,
        ),
    )
}

/**
 * The home screen of apps: the oven's interior with its light on, the lock and the menu on top,
 * the owner's sign-in or approval card and any invite still joining, then the apps. Before
 * anything is saved, the welcome takes the grid's place.
 */
@Composable
fun LauncherView(state: LauncherState) {
    val colors = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val context = LocalContext.current
    // By ID, so the lock, which takes the launcher apart, keeps a rename and its text.
    var renamingID by rememberSaveable { mutableStateOf<UUID?>(null) }
    val renaming = state.apps.firstOrNull { it.id == renamingID }
    var clearing by remember { mutableStateOf<WebApp?>(null) }
    var removing by remember { mutableStateOf<WebApp?>(null) }
    var leaving by remember { mutableStateOf<Membership?>(null) }
    var noMailApp by remember { mutableStateOf<MailDraft?>(null) }
    // Covered by a screen or an app, the launcher stays composed beneath it. Touch doesn't reach
    // it, and this keeps TalkBack and a keyboard's Tab off its hidden buttons and tiles, which an
    // open app's band, drawn over the top bar, would otherwise leave reachable.
    val focus = if (state.covered) Modifier.clearAndSetSemantics {}.focusProperties { onEnter = { cancelFocusChange() } }.focusGroup() else Modifier
    // And focus already inside, on More just tapped from a keyboard, say, lets go as it's covered,
    // as does a dialog of its own, which would stay over an app a link opens. Only focus on
    // Ovenlight's own controls: an app's page takes focus as it opens, and keeps it.
    val focusManager = LocalFocusManager.current
    val view = LocalView.current
    LaunchedEffect(state.covered) {
        if (!state.covered) return@LaunchedEffect
        if (view.isFocused) focusManager.clearFocus(force = true)
        renamingID = null
        clearing = null
        removing = null
        leaving = null
        noMailApp = null
    }
    Box(Modifier.fillMaxSize().background(LocalOvenColors.current.ovenInterior).then(focus)) {
        LampLight(level = 0.6f)
        CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                HomeTopBar(state)
                if (state.showsWelcome) {
                    LauncherWelcome(
                        join = state::join, signIn = state.signIn, cancel = state.cancelSignIn,
                        button = SignInButton.of(state.signInStage, state.phoneOffline),
                        setUp = { state.present(RootSheet.SetUpComputer) }, modifier = Modifier.weight(1f), landed = state.ownerState.landed,
                    )
                } else PullToRefreshBox(state.refreshing, state.refresh, Modifier.weight(1f), contentAlignment = Alignment.TopCenter) {
                    // Drags and edits stop the grid's scrolling, which is what the pull follows, so they never start one.
                    HomeScreenGrid(
                        apps = state.apps, ownerEnabled = state.ownerEnabled, icon = state.icon, iconRevisions = state.iconRevisions,
                        offline = state.offline, copies = state.copies, open = state.open, move = state.move,
                        addApp = { state.present(RootSheet.AddApp) },
                        modifier = Modifier.fillMaxSize(), covered = state.covered, phoneOffline = state.phoneOffline,
                        header = {
                            OwnerCardView(state)
                            PendingInvitesBanner(
                                state.pendingInvites, state.phases, held = state::heldApp, open = { state.present(RootSheet.Join(JoinRequest(Result.success(it)))) },
                                modifier = Modifier.padding(horizontal = 24.dp),
                            )
                            state.pilotLightCard?.let { line -> PilotLightCardView(line, state) }
                        },
                    ) { app, close ->
                        AppMenu(
                            SharingFixture.apply(app), close, state,
                            rename = { renamingID = app.id },
                            refreshIcon = { state.refreshIcon(app.id) },
                            reportProblem = { state.problemReport(app)?.let { if (!it.send(context)) noMailApp = it } },
                            leave = { leaving = state.memberships.firstOrNull { it.id == app.membershipID } },
                            clearData = { clearing = app },
                            remove = { removing = app },
                        )
                    }
                }
            }
        }
    }

    renaming?.let { app -> RenameDialog(app, onDismiss = { renamingID = null }) { state.rename(app.id, it) } }
    clearing?.let { app ->
        Confirmation(
            title = stringResource(R.string.launcher_clear_data_title, app.name), message = stringResource(R.string.launcher_clear_data_message),
            confirm = stringResource(R.string.launcher_clear_data), onDismiss = { clearing = null },
        ) {
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            state.clearData(app.id)
        }
    }
    removing?.let { app ->
        Confirmation(
            title = stringResource(R.string.remove_title, app.name),
            message = app.sharedBy?.let(ConnectionCopy::removeSharedDetail)
                // One found on the owner's computers stays removed: discovery skips its host from now on.
                ?: stringResource(if (app.discovered) R.string.launcher_remove_discovered_message else R.string.launcher_remove_message),
            confirm = stringResource(R.string.launcher_remove_app), onDismiss = { removing = null },
        ) {
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            state.remove(app.id)
        }
    }
    leaving?.let { membership ->
        LeaveConfirmation(membership.ownerName, onDismiss = { leaving = null }) { state.leave(membership.id) }
    }
    noMailApp?.let { NoEmailAppDialog(it, onDismiss = { noMailApp = null }) }
}

/** The text in the top row and the pill stops growing at 1.3 times, so a message in the row wraps onto fewer lines. */
@Composable
internal fun CappedFontScale(content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val capped = remember(density) { if (density.fontScale > 1.3f) Density(density.density, 1.3f) else density }
    CompositionLocalProvider(LocalDensity provides capped, content = content)
}

/**
 * The launcher's only controls, bare icons as on a phone's home screen: Lock on the start side
 * and the menu on the end, with Ovenlight's connection between them while it matters.
 */
@Composable
private fun HomeTopBar(state: LauncherState) {
    CappedFontScale {
        // Icons 16 dp from the edges, as in a top app bar.
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            // Nothing is saved while the welcome shows, so there's nothing to lock. Its spot stays, keeping the pill centered.
            Box(Modifier.size(48.dp)) {
                if (!state.showsWelcome) {
                    IconButton(onClick = state.lock) {
                        Icon(painterResource(R.drawable.ic_lock), contentDescription = stringResource(R.string.lock_ovenlight))
                    }
                }
            }
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                // Connect my computer's button says how its sign-in is going.
                if (!state.signInPending) TailnetStatusPill(state.ownerState, state.ownerLockedOut, state.phoneOffline, state.ownerCard?.isProblem == true, state.retry)
            }
            Box {
                var expanded by remember { mutableStateOf(false) }
                // As the launcher's dialogs: covered, the menu goes rather than stay over what covers it.
                LaunchedEffect(state.covered) { if (state.covered) expanded = false }
                // TalkBack's way to the pull, where the welcome isn't up, besides the menu's.
                val refreshLabel = stringResource(R.string.refresh)
                val refresh = if (state.showsWelcome) Modifier else Modifier.semantics { customActions = listOf(CustomAccessibilityAction(refreshLabel) { state.refresh(); true }) }
                IconButton(onClick = { expanded = true }, modifier = refresh) {
                    Icon(painterResource(R.drawable.ic_more_vert), contentDescription = stringResource(R.string.launcher_more))
                }
                RoundedMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    val close = { expanded = false }
                    // Add app opens only the owner's own computers' apps.
                    if (state.ownerEnabled) AppMenuItem(close, stringResource(R.string.launcher_add_app), R.drawable.ic_add) { state.present(RootSheet.AddApp) }
                    AppMenuItem(close, ConnectionCopy.joinWithInvite, R.drawable.ic_person_add, action = state::join)
                    if (state.showsSharing) {
                        AppMenuItem(close, stringResource(R.string.launcher_people_sharing), R.drawable.ic_group) { state.present(RootSheet.Sharing()) }
                    }
                    // What a pull does, for someone who doesn't know to pull.
                    if (!state.showsWelcome) AppMenuItem(close, refreshLabel, R.drawable.ic_refresh, action = state.refresh)
                    HorizontalDivider()
                    AppMenuItem(close, stringResource(R.string.settings), R.drawable.ic_settings) { state.present(RootSheet.Settings()) }
                }
            }
        }
    }
}

/** What the pill between the corner controls says. */
private sealed interface Pill {
    data object Connecting : Pill
    data object Offline : Pill
    data class Failed(val message: String) : Pill
    /** Nothing to try: stuck, or locked out. */
    data class Notice(val message: String) : Pill
}

/**
 * Connecting, a failure with a retry, or Offline while the phone has no network (over anything
 * but a stuck node), in a small pill between the corner controls, fading from one to the next.
 * Nothing when connected or off. Beside a card that explains a problem ([cardUp]) only Offline
 * shows, since the card is the one surface for the rest. Ready and [lockedOut] isn't connected.
 */
@Composable
private fun TailnetStatusPill(state: NodeState, lockedOut: Boolean, phoneOffline: Boolean, cardUp: Boolean, retry: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    // Only after a beat busy, as an app's placeholder waits, so a quick reconnect never shows it.
    var busyAWhile by remember { mutableStateOf(false) }
    LaunchedEffect(state.isBusy) {
        busyAWhile = false
        if (state.isBusy) {
            delay(700)
            busyAWhile = true
        }
    }
    // With no network the phone is what can't reach anything, whatever the node last said: a node
    // that still reads ready, a failure Try again can't fix, or a guest's apps.
    val shown = when {
        phoneOffline && (cardUp || !state.isStuck) -> Pill.Offline
        cardUp -> null
        state.isBusy -> if (busyAWhile) Pill.Connecting else null
        state.isStuck -> Pill.Notice(ConnectionCopy.stuck)
        state is NodeState.Failed -> Pill.Failed(state.message)
        state == NodeState.Ready && lockedOut -> Pill.Notice(ConnectionCopy.lockedOut)
        else -> null
    }
    val pill = Modifier.minimumInteractiveComponentSize().height(32.dp).clip(CircleShape).background(colors.surfaceContainerHigh)
    // A message takes the lines it needs.
    val block = Modifier.heightIn(min = 32.dp).clip(RoundedCornerShape(16.dp)).background(colors.surfaceContainerHigh)
    val text = MaterialTheme.typography.labelLarge
    // A failure is said as it shows, as a sharing error is. Connecting, offline and locked out stay
    // quiet, as on the iPhone.
    AnimatedContent(
        shown, Modifier.semantics { if (shown is Pill.Failed) liveRegion = LiveRegionMode.Polite }, transitionSpec = { fadeIn() togetherWith fadeOut() }, contentAlignment = Alignment.Center, label = "pill",
    ) { current ->
        when (current) {
            null -> Unit
            Pill.Connecting, Pill.Offline -> Row(
                pill.semantics(mergeDescendants = true) {}.padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                if (current == Pill.Offline) {
                    Icon(painterResource(R.drawable.ic_wifi_off), contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
                } else {
                    CircularProgressIndicator(Modifier.size(16.dp).clearAndSetSemantics {}, strokeWidth = 2.dp)
                }
                Text(if (current == Pill.Offline) ConnectionCopy.offlineStatus else ConnectionCopy.connecting, style = text, color = colors.onSurfaceVariant, maxLines = 1)
            }
            // Nothing to try, and the message is the instruction.
            is Pill.Notice -> Row(
                block.semantics(mergeDescendants = true) {}.padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.ic_warning), contentDescription = null, tint = colors.tertiary, modifier = Modifier.size(18.dp))
                Text(current.message, style = text, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f, fill = false))
            }
            is Pill.Failed -> {
                val tryAgain = stringResource(R.string.try_again)
                Row(
                    // Read as what it shows, "Try again" included.
                    Modifier.minimumInteractiveComponentSize().then(block).clickable(role = Role.Button, onClick = retry).padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(R.drawable.ic_warning), contentDescription = null, tint = colors.tertiary, modifier = Modifier.size(18.dp))
                    Text(current.message, style = text, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f, fill = false))
                    Text(tryAgain, style = text, color = colors.primary, maxLines = 1)
                }
            }
        }
    }
}

/**
 * The one card over the launcher while owner mode is on and no app of the owner's is found, and
 * the sign-in or approval card over their apps (OwnerEmptyState on iPhone). Nothing for a guest,
 * or for an owner connected with apps.
 */
sealed interface OwnerEmptyState {
    /** Sign in: Tailscale's page at [url], or with none yet, Connect my computer's sign-in ([NodeManager.signIn]), which starts the node again if it must. */
    data class Connect(val url: URI?) : OwnerEmptyState

    data object Approve : OwnerEmptyState

    /**
     * The node failed: its button starts it again ([NodeManager.signIn]), [tryAgain]. Not for a
     * stuck node, which only reopening Ovenlight gets past ([NodeState.isStuck]): the card says
     * so, and offers nothing.
     */
    data class Failed(val tryAgain: Boolean) : OwnerEmptyState

    /** Signed in, the node on its way to ready or its first look since not back. */
    data object Finding : OwnerEmptyState

    /** Ready, and no app of the owner's yet. */
    data object SignedIn : OwnerEmptyState

    /** Tailnet Lock keeps the owner's node out ([TailnetStatus.isLockedOut]), so no app of theirs can show. */
    data object LockedOut : OwnerEmptyState

    /** A card that explains a problem or the step past it, beside which the pill stays quiet. */
    val isProblem: Boolean get() = this is Connect || this == Approve || this is Failed || this == LockedOut

    companion object {
        fun of(ownerEnabled: Boolean, state: NodeState, hasAccount: Boolean, lockedOut: Boolean, apps: List<WebApp>, looked: Boolean): OwnerEmptyState? = when {
            !ownerEnabled -> null
            // A page whose URL went with no netmap yet: Try again waits on it again ([NodeManager.signIn]).
            state is NodeState.NeedsLogin -> if (state.url != null) Connect(state.url) else Failed(tryAgain = true)
            state == NodeState.AwaitingApproval -> Approve
            // One someone shared doesn't count, so a guest who turns owner sees the card too.
            apps.any { !it.isShared } -> null
            lockedOut -> LockedOut
            state.isStuck -> Failed(tryAgain = false)
            // Starting, stopped or failed before any account: the step is still the sign-in.
            !hasAccount -> Connect(null)
            state is NodeState.Failed -> Failed(tryAgain = true)
            state == NodeState.Ready && looked -> SignedIn
            else -> Finding
        }
    }
}

/**
 * [LauncherState.ownerCard], above the apps. A card that goes as the owner's first app arrives
 * fades as it shrinks a little, with a success haptic and TalkBack told the app is here.
 */
@Composable
private fun OwnerCardView(state: LauncherState) {
    val card = state.ownerCard
    val haptics = LocalHapticFeedback.current
    var arrived by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf(card) }
    if (card != null) shown = card
    val waiting = card is OwnerEmptyState.SignedIn || card is OwnerEmptyState.Finding
    var wasWaiting by remember { mutableStateOf(waiting) }
    LaunchedEffect(waiting, state.apps) {
        val first = state.apps.firstOrNull { !it.isShared }
        if (wasWaiting && !waiting && first != null) {
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            arrived = SetUpComputer.arrived(first.name)
        }
        wasWaiting = waiting
    }
    // Said as it changes, as Set up my computer's third step is: there from the waiting card on, so the arrival is a change TalkBack hears.
    if (waiting || wasWaiting || arrived.isNotEmpty()) {
        Box(Modifier.fillMaxWidth().height(1.dp).semantics { liveRegion = LiveRegionMode.Polite; if (arrived.isNotEmpty()) contentDescription = arrived })
    }
    AnimatedVisibility(card != null, enter = fadeIn(), exit = fadeOut() + scaleOut(targetScale = 0.96f)) {
        shown?.let { OwnerCard(it, state) }
    }
}

@Composable
private fun OwnerCard(card: OwnerEmptyState, state: LauncherState) {
    val modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp)
    when (card) {
        // Once connected before, without a sign-out since, it says the sign-in ended.
        is OwnerEmptyState.Connect -> {
            val again = state.signedInBefore
            // Before the first sign-in, the way back from owner mode, as Settings' Stop using
            // my own computers, with its confirmation when found apps would go. Back on the welcome
            // screen, it opens Join with invite, as its label says.
            var confirming by remember { mutableStateOf<(() -> Unit)?>(null) }
            LaunchedEffect(state.covered) { if (state.covered) confirming = null }
            val wayBack: @Composable ColumnScope.() -> Unit = {
                if (!again) {
                    val toWelcome = state.stoppingOwnerShowsWelcome
                    val undo = {
                        state.stopOwner()
                        if (toWelcome) state.present(RootSheet.Join(JoinRequest()))
                    }
                    TextButton(onClick = { if (state.hasFoundApps) confirming = undo else undo() }, Modifier.align(Alignment.CenterHorizontally)) {
                        Text(stringResource(if (toWelcome) R.string.launcher_have_invite else R.string.not_now))
                    }
                }
            }
            // With no page yet, Connect my computer's sign-in, its button busy as on the welcome.
            val button = if (card.url == null) SignInButton.of(state.signInStage, state.phoneOffline) else SignInButton.Idle
            LauncherCard(
                R.drawable.ic_lan, stringResource(if (again) R.string.launcher_sign_in_again_title else R.string.launcher_connect_title),
                AnnotatedString(stringResource(if (again) R.string.launcher_sign_in_again_body else R.string.launcher_connect_body)),
                when (button) {
                    SignInButton.Idle -> stringResource(if (again) R.string.app_sign_in else R.string.launcher_connect)
                    SignInButton.Starting, SignInButton.Slow, SignInButton.Offline -> SignInButton.busyWords(state.ownerState.landed)
                    SignInButton.Failed -> stringResource(R.string.try_again)
                },
                modifier, busy = button.busy,
                below = {
                    SignInLine(button, Modifier.align(Alignment.CenterHorizontally), textAlign = TextAlign.Center)
                    wayBack()
                },
                action = { card.url?.let { state.present(RootSheet.Login(it)) } ?: state.signIn() },
            )
            confirming?.let { undo ->
                val stop = stringResource(R.string.settings_stop_using_my_own_computers)
                Confirmation(stringResource(R.string.settings_stop_using_title), signOutDetail(state.pilotLightRenews, state.pilotLightOnHold), stop, onDismiss = { confirming = null }, action = undo)
            }
        }
        OwnerEmptyState.Approve -> LauncherCard(
            R.drawable.ic_verified_user, stringResource(R.string.approve_this_phone), approveBody(state.deviceName), stringResource(R.string.launcher_open_machines),
            modifier, action = { state.present(RootSheet.Approve) }, spoken = approveSpoken(state.deviceName),
            below = { UseDifferentAccount(state, Modifier.align(Alignment.CenterHorizontally)) },
        )
        is OwnerEmptyState.Failed -> {
            val button = SignInButton.of(state.signInStage, state.phoneOffline)
            LauncherCard(
                R.drawable.ic_warning,
                if (card.tryAgain) stringResource(R.string.launcher_failed_title) else ConnectionCopy.stuckTitle,
                AnnotatedString(if (card.tryAgain) stringResource(R.string.launcher_failed_body) else ConnectionCopy.stuckBody),
                if (!card.tryAgain) null else if (button.busy) LauncherWelcome.starting else stringResource(R.string.launcher_failed_button),
                modifier, busy = button.busy,
                below = { if (card.tryAgain) SignInLine(button, Modifier.align(Alignment.CenterHorizontally), textAlign = TextAlign.Center) },
                action = state.signIn,
            )
        }
        OwnerEmptyState.Finding -> FindingCard(modifier)
        OwnerEmptyState.SignedIn -> LauncherCard(
            R.drawable.ic_check, stringResource(R.string.launcher_signed_in_title), AnnotatedString(stringResource(R.string.launcher_signed_in_body)),
            LauncherWelcome.setUp, modifier, action = { state.present(RootSheet.SetUpComputer) },
            footnote = state.ownerStatus?.account?.loginName?.let { stringResource(R.string.launcher_signed_in_as, it) },
            below = { UseDifferentAccount(state, Modifier.align(Alignment.CenterHorizontally)) },
        )
        // Try again is a pull: the node's status read now, then a look for apps.
        OwnerEmptyState.LockedOut -> LauncherCard(
            R.drawable.ic_warning, ConnectionCopy.lockedOut, AnnotatedString(ConnectionCopy.lockedOutDetail), stringResource(R.string.try_again), modifier,
            busy = state.refreshing, action = state.refresh,
        )
    }
}

/** The way out for someone signed in with the wrong account, which Sign out in Settings confirms in the same words. */
@Composable
private fun UseDifferentAccount(state: LauncherState, modifier: Modifier = Modifier) {
    var confirming by remember { mutableStateOf(false) }
    LaunchedEffect(state.covered) { if (state.covered) confirming = false }
    TextButton(onClick = { if (state.hasFoundApps) confirming = true else state.useDifferentAccount() }, modifier) {
        Text(stringResource(R.string.launcher_use_different_account))
    }
    if (confirming) {
        Confirmation(
            stringResource(R.string.settings_sign_out_title), signOutDetail(state.pilotLightRenews, state.pilotLightOnHold), stringResource(R.string.settings_sign_out),
            onDismiss = { confirming = false }, action = state.useDifferentAccount,
        )
    }
}

/** Looking for your apps, in the cards' shape, with a spinner. */
@Composable
private fun FindingCard(modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    ElevatedCard(shape = RoundedCornerShape(28.dp), colors = CardDefaults.elevatedCardColors(containerColor = cardColor), modifier = modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp).semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(24.dp).clearAndSetSemantics {}, strokeWidth = 2.5.dp)
            }
            Text(stringResource(R.string.launcher_finding), style = MaterialTheme.typography.titleMedium, color = colors.onSurface, modifier = Modifier.weight(1f))
        }
    }
}

/** The Pilot Light card, once, the first time Pilot Light would have helped (PilotLightCard on iPhone). */
@Composable
private fun PilotLightCardView(line: String, state: LauncherState) {
    LaunchedEffect(Unit) { state.pilotLightCardShown() }
    LauncherCard(
        R.drawable.ic_local_fire_department, stringResource(R.string.settings_pilot_light), AnnotatedString(line), PilotLightCopy.SEE_PILOT_LIGHT,
        Modifier.padding(horizontal = 24.dp, vertical = 6.dp), action = { state.present(RootSheet.Settings(SettingsPage.PilotLight)) },
        close = state.closePilotLightCard, tonal = true,
    )
}

/** How to approve this phone, its name in bold. */
@Composable
internal fun approveBody(deviceName: String): AnnotatedString {
    val body = stringResource(R.string.launcher_approve_body, deviceName)
    val start = body.indexOf(deviceName)
    return buildAnnotatedString {
        append(body)
        if (deviceName.isNotEmpty() && start >= 0) addStyle(SpanStyle(fontWeight = FontWeight.Bold), start, start + deviceName.length)
    }
}

/** [approveBody] as TalkBack reads it: the menu's glyph is said in words, not as bullets. */
@Composable
internal fun approveSpoken(deviceName: String): String = stringResource(R.string.launcher_approve_body_spoken, deviceName)

/** The launcher's cards, and an invite joining: white on the light, a step up from the dark. */
internal val cardColor: Color
    @Composable get() = MaterialTheme.colorScheme.let { if (isSystemInDarkTheme()) it.surfaceContainerHigh else it.surfaceContainerLowest }

/** A step the owner takes, on the launcher or over an open app: its icon and title, what to do, the button, and [below] that. */
@Composable
internal fun LauncherCard(
    icon: Int,
    title: String,
    body: AnnotatedString?,
    button: String?,
    modifier: Modifier = Modifier,
    container: Color = cardColor,
    below: @Composable ColumnScope.() -> Unit = {},
    action: () -> Unit,
    /** Closes a card that can be put away. */
    close: (() -> Unit)? = null,
    /** What TalkBack reads for [body], when the body has a glyph that reads badly. */
    spoken: String? = null,
    /** Small print under [body]. */
    footnote: String? = null,
    /** The button's work is under way: a spinner, and it can't be tapped again. */
    busy: Boolean = false,
    /** An offer rather than a step: a tonal button at Material's height, below the apps in rank. */
    tonal: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    ElevatedCard(shape = RoundedCornerShape(28.dp), colors = CardDefaults.elevatedCardColors(containerColor = container), modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(40.dp).background(colors.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                    Icon(painterResource(icon), contentDescription = null, tint = colors.onPrimaryContainer)
                }
                Text(title, style = MaterialTheme.typography.titleMedium, color = colors.onSurface, modifier = Modifier.weight(1f).semantics { heading() })
                close?.let {
                    IconButton(onClick = it) { Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.close), tint = colors.onSurfaceVariant) }
                }
            }
            body?.let {
                val read = if (spoken == null) Modifier else Modifier.semantics { contentDescription = spoken }
                Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = read)
            }
            footnote?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
            if (tonal) {
                button?.let { FilledTonalButton(onClick = action, modifier = Modifier.fillMaxWidth()) { Text(it) } }
            } else button?.let {
                val filled = ButtonDefaults.buttonColors()
                Button(
                    onClick = { if (!busy) action() }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp), enabled = !busy,
                    // Busy, it looks as it did: only the spinner says so, as the welcome's sign-in button.
                    colors = filled.copy(disabledContainerColor = filled.containerColor, disabledContentColor = filled.contentColor),
                ) {
                    if (busy) {
                        CircularProgressIndicator(Modifier.size(18.dp).clearAndSetSemantics {}, color = LocalContentColor.current, strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(it, style = MaterialTheme.typography.titleMedium)
                }
            }
            below()
        }
    }
}

/**
 * An app's touch-and-hold menu: a header naming it, where it comes from and what its tile's
 * badge means (iOS's preview card), then what the person can do with it, the destructive actions last.
 */
@Composable
private fun ColumnScope.AppMenu(
    app: WebApp,
    close: () -> Unit,
    state: LauncherState,
    rename: () -> Unit,
    refreshIcon: () -> Unit,
    reportProblem: () -> Unit,
    leave: () -> Unit,
    clearData: () -> Unit,
    remove: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    // The menu is open: bring its People count and Share up to date.
    LaunchedEffect(Unit) { if (!app.isShared) state.refreshSharing() }
    val info = state.sharing(app)
    val plan = AppMenuPlan.plan(app, admin = info?.let { (machine, admin) -> admin to machine.guests }, apps = state.apps)
    Column(Modifier.widthIn(max = 280.dp).padding(horizontal = 12.dp, vertical = 8.dp).semantics(mergeDescendants = true) { heading() }) {
        Text(app.name, style = MaterialTheme.typography.titleSmall, color = colors.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
        // Whole at any text size: the address or owner is what tells two apps of one name apart.
        Text(app.sharedBy?.let(ConnectionCopy::sharedBy) ?: app.host, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        // What the tile's badge means, which the badge alone doesn't say.
        val offline = app.id in state.offline
        ConnectionCopy.badge(offline, state.copies[app.id]?.takeIf { offline }, state.phoneOffline, stringResource(R.string.launcher_offline), hours24())?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
    state.addToHomeScreen?.let { pin ->
        AppMenuItem(close, stringResource(R.string.launcher_add_to_home_screen), R.drawable.ic_add_to_home_screen) { pin(app) }
    }
    AppMenuItem(close, stringResource(R.string.launcher_rename), R.drawable.ic_edit, action = rename)
    AppMenuItem(close, stringResource(R.string.launcher_refresh_icon), R.drawable.ic_refresh, action = refreshIcon)
    if (plan != AppMenuPlan()) {
        HorizontalDivider()
        when (plan.share) {
            AppMenuPlan.Share.Available -> info?.let { (machine, admin) ->
                AppMenuItem(close, stringResource(R.string.share), R.drawable.ic_share) { state.share(machine, admin) }
            }
            AppMenuPlan.Share.NotShareable -> info?.let { (_, admin) ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(stringResource(R.string.share))
                            Text(AppMenuPlan.notShareableDetail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_share), contentDescription = null) },
                    onClick = {
                        close()
                        state.present(RootSheet.ShareSetUp(app.name, admin.slug))
                    },
                )
            }
            AppMenuPlan.Share.Hidden -> Unit
        }
        val people = plan.people
        if (people != null && info != null) {
            AppMenuItem(close, AppMenuPlan.peopleTitle(people), R.drawable.ic_group) { state.present(RootSheet.People(info.first.id, info.second.slug)) }
        }
        if (plan.reportProblem) AppMenuItem(close, ConnectionCopy.reportProblem, R.drawable.ic_flag, action = reportProblem)
        plan.leaveOwner?.let { AppMenuItem(close, ConnectionCopy.leaveApps(it), R.drawable.ic_logout, destructive = true, action = leave) }
    }
    HorizontalDivider()
    AppMenuItem(close, stringResource(R.string.launcher_clear_data), R.drawable.ic_ink_eraser, action = clearData)
    AppMenuItem(close, stringResource(R.string.launcher_remove_app), R.drawable.ic_delete, destructive = true, action = remove)
}

@Composable
private fun RenameDialog(app: WebApp, onDismiss: () -> Unit, save: (String) -> Unit) {
    val name = rememberTextFieldState(app.name)
    val focus = remember { FocusRequester() }
    // Only spaces is no name.
    val trimmed = name.text.toString().trimmingWhitespaceAndNewlines()
    val done = {
        if (trimmed.isNotEmpty()) save(trimmed)
        onDismiss()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.launcher_rename_title)) },
        text = {
            OutlinedTextField(
                name, label = { Text(stringResource(R.string.launcher_name)) }, lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), onKeyboardAction = { done() },
                modifier = Modifier.focusRequester(focus),
            )
            // Here, in the dialog's own window, so the field is there to take focus.
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = { TextButton(onClick = done, enabled = trimmed.isNotEmpty()) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Add app (AddAppView in LauncherView.swift), from the model. */
@Composable
fun AddAppView(model: AppModel, onClose: () -> Unit) {
    val nodes = model.nodes
    val registry = model.registry
    val ownerEnabled by nodes.ownerEnabled.collectAsState()
    val ownerState by nodes.owner.state.collectAsState()
    val ownerStatus by nodes.owner.status.collectAsState()
    // The owner's tailnet, the only place Add app opens apps from. Null until they sign in.
    val ownerSuffix = remember(ownerEnabled, ownerStatus) { if (ownerEnabled) nodes.owner.magicDNSSuffixSeen else null }
    AddAppDialog(
        ownerSuffix, ownerState, ownerEnabled = ownerEnabled,
        add = { url ->
            val listed = registry.apps
            val app = registry.add(url)
            if (listed.any { it.id == app.id }) {
                // Already here: it opens rather than coming twice.
                model.router.open(app)
            } else {
                // An app discovery already found (one removed, then added back) joins it at once.
                model.scope.launch { registry.mergeDiscovered(nodes.owner.discovered.value) }
            }
        },
        present = model.router::present, onClose = onClose,
    )
}

/**
 * Add app: an https address on the owner's own computers, once they're connected to them.
 * Before that it says to connect first, with the next step; apps anywhere else come by invite.
 */
@Composable
fun AddAppDialog(
    ownerSuffix: String?,
    ownerState: NodeState,
    add: (URI) -> Unit,
    present: (RootSheet) -> Unit,
    onClose: () -> Unit,
    ownerEnabled: Boolean = true,
) {
    // Add app shows only with owner mode on, and goes if it goes off under it.
    if (!ownerEnabled) LaunchedEffect(Unit) { onClose() }
    val field = rememberTextFieldState()
    val text = field.text.toString()
    // The address Add was tapped with that isn't on the owner's own computers, until it's changed.
    var refused by remember { mutableStateOf<String?>(null) }
    val haptics = LocalHapticFeedback.current
    val submit = {
        val url = AppAddress.ownURL(text, ownerSuffix)
        if (url == null) {
            refused = text.takeIf { AppAddress.url(it, ownerSuffix) != null }
        } else {
            add(url)
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            onClose()
        }
    }
    // Before the owner is connected, the way there.
    val next: Pair<String, () -> Unit>? = when {
        ownerSuffix != null -> null
        ownerState is NodeState.NeedsLogin && ownerState.url != null -> stringResource(R.string.sign_in_to_your_computers) to { present(RootSheet.Login(ownerState.url)) }
        ownerState == NodeState.AwaitingApproval -> stringResource(R.string.approve_this_phone) to { present(RootSheet.Approve) }
        else -> null
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.launcher_add_app)) },
        text = {
            if (ownerSuffix == null) return@AlertDialog DialogText(AppAddress.beforeConnected(ownerState))
            val warning = when {
                text.trimmingWhitespace().lowercase().startsWith("http://") -> stringResource(R.string.add_app_insecure)
                refused == text -> AppAddress.notYourComputer
                else -> null
            }
            val focus = remember { FocusRequester() }
            OutlinedTextField(
                field,
                label = { Text(stringResource(R.string.add_app_address)) },
                placeholder = { Text("my-app.$ownerSuffix") },
                lineLimits = TextFieldLineLimits.SingleLine,
                isError = warning != null,
                supportingText = { if (warning == null) Text(stringResource(R.string.add_app_footer)) else FieldWarning(warning) },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done,
                ),
                onKeyboardAction = { submit() },
                modifier = Modifier.focusRequester(focus),
            )
            // Here, in the dialog's own window, so the field is there to take focus.
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = {
            if (ownerSuffix != null) {
                TextButton(onClick = submit, enabled = AppAddress.url(text, ownerSuffix) != null) { Text(stringResource(R.string.add_app_add)) }
            } else {
                next?.let { (label, action) -> TextButton(onClick = action) { Text(label) } }
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.cancel)) } },
    )
}

/** A row of a menu, which closes the menu before it acts; a destructive one is in the error color. */
@Composable
internal fun AppMenuItem(close: () -> Unit, label: String, icon: Int, destructive: Boolean = false, action: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    DropdownMenuItem(
        text = { Text(label) },
        leadingIcon = { Icon(painterResource(icon), contentDescription = null) },
        onClick = {
            close()
            action()
        },
        colors = if (destructive) MenuDefaults.itemColors(textColor = colors.error, leadingIconColor = colors.error) else MenuDefaults.itemColors(),
    )
}

/** Every menu in Ovenlight: a DropdownMenu with Material 3 Expressive's rounder corners, over the page while it's open ([CoversPage]). */
@Composable
internal fun RoundedMenu(expanded: Boolean, onDismissRequest: () -> Unit, content: @Composable ColumnScope.() -> Unit) =
    DropdownMenu(expanded = expanded, onDismissRequest = onDismissRequest, shape = RoundedCornerShape(16.dp)) {
        CoversPage()
        content()
    }

/** A confirmation whose button is in the error color, as iOS marks destructive ones red. */
@Composable
internal fun Confirmation(
    title: String,
    message: String?,
    confirm: String,
    onDismiss: () -> Unit,
    cancel: String = stringResource(R.string.cancel),
    action: () -> Unit,
) {
    CoversPage()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = message?.let { { DialogText(it) } },
        confirmButton = {
            TextButton(
                // The action first, so a dismiss can tell a confirm it started from a cancel.
                onClick = {
                    action()
                    onDismiss()
                },
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(confirm) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(cancel) } },
    )
}

/** Leaving an owner's apps, asked the same way from the launcher, an app's menu and Settings. */
@Composable
internal fun LeaveConfirmation(owner: String, onDismiss: () -> Unit, leave: () -> Unit) = Confirmation(
    ConnectionCopy.leaveTitle(owner), ConnectionCopy.leaveDetail(owner), stringResource(R.string.leave), onDismiss, action = leave,
)
