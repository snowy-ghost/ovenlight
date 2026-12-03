package com.snowyghost.ovenlight

import android.app.admin.DevicePolicyManager
import android.content.Intent
import android.provider.Settings as SystemSettings
import androidx.activity.compose.LocalActivity
import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Someone who shared apps with this phone, as Shared with you lists them. */
data class SharedOwner(
    val membershipID: String,
    val ownerName: String,
    val apps: List<WebApp>,
    /** Invites still joining for apps not here yet: each invite, and why joining stopped (null while it goes on). */
    val joining: List<Pair<InviteLink, String?>> = emptyList(),
)

/** The owner's own computers, once they chose to use them. */
data class OwnerSettings(
    val state: NodeState,
    val account: TailnetStatus.User? = null,
    val tailnet: String? = null,
    /** See [NodeManager.ownerHasNoAccount]: Use my own computers can still be taken back. */
    val hasNoAccount: Boolean = false,
    val deviceName: String = "",
    /** Apps found on the owner's computers, which Sign out and Stop using my own computers remove, so either asks first. */
    val hasFoundApps: Boolean = false,
    /** See [TailnetStatus.isLockedOut]. */
    val lockedOut: Boolean = false,
    /** See [NodeManager.signInPending]: a landed sign-in is connecting while it waits. */
    val signInPending: Boolean = false,
) {
    /** Who "Connected as" names: only once connected with an account. */
    val connectedAs: String?
        get() = account?.takeIf { state == NodeState.Ready && !lockedOut }?.let { it.displayName.ifEmpty { it.loginName } }
    val summary: String get() = state.summary(lockedOut, signInPending)

    /** Signed in and not at a sign-in: Settings has one row for the computers, which opens their page ([SettingsPage.Computers]). */
    val hasPage: Boolean get() = !hasNoAccount && state !is NodeState.NeedsLogin

    companion object {
        /** As Settings shows the owner's node: its [state], and its account, tailnet and lock from its last [status]. */
        fun of(state: NodeState, status: TailnetStatus?, hasNoAccount: Boolean = false, deviceName: String = "", hasFoundApps: Boolean = false, signInPending: Boolean = false) = OwnerSettings(
            state, status?.account, status?.tailnet?.name?.takeIf { it.isNotEmpty() }, hasNoAccount, deviceName, hasFoundApps, lockedOut = status?.isLockedOut == true, signInPending,
        )
    }
}

/** What Settings shows and what its rows do, so tests can drive it without an [AppModel]. */
data class SettingsState(
    /** Seconds in the background before the lock (see [LockManager.lockAfterSeconds]). */
    val lockAfterSeconds: Int = LockManager.DEFAULT_LOCK_AFTER,
    val noScreenLock: Boolean = false,
    val shared: List<SharedOwner> = emptyList(),
    /** The shared apps' icons, as the launcher draws them. */
    val iconRevisions: Map<UUID, Int> = emptyMap(),
    val icon: (WebApp) -> Bitmap? = { null },
    /** Null until the owner chose Use my own computers. */
    val owner: OwnerSettings? = null,
    val version: String = "",
    val build: Int = 0,
    val setLockAfter: (Int) -> Unit = {},
    /** The screen lock again, before the lock is turned off (see UnlockPrompt.confirm). */
    val confirm: suspend (reason: String) -> Boolean = { true },
    val setScreenLock: () -> Unit = {},
    val leave: (String) -> Unit = {},
    val useMyOwnComputers: () -> Unit = {},
    val signIn: (URI) -> Unit = {},
    val approve: () -> Unit = {},
    /** Sign out, and Stop using my own computers before a sign-in: one action (see [NodeManager.disableOwner]). */
    val stopUsingMyOwnComputers: () -> Unit = {},
    val reconnect: () -> Unit = {},
    /** Opens Contact us in the mail app; the draft when the phone has none. */
    val contactUs: () -> MailDraft? = { null },
    val privacyPolicy: () -> Unit = {},
    /** Ovenlight's page on Google Play (see [StorePage]). */
    val rate: () -> Unit = {},
    /** The licenses for Acknowledgements, or null when the build lacks them. */
    val notices: suspend () -> String? = { null },
    /** Pilot Light covers the owner, which its row says, with Android's notifications off for Ovenlight if they are. */
    val pilotLightOn: Boolean = false,
    val notificationsOff: Boolean = false,
    /** This account's subscription is paused or on hold, which its row says when nothing else covers the owner: signed out, the row stays for it too. */
    val pilotLightOnHold: Boolean = false,
    /** This phone's purchase covers and no computer has taken it yet, nor is remembered on: the row says Subscribed, as the page's title does, unless something's wrong. */
    val pilotLightSubscribed: Boolean = false,
    /** This phone holds a purchase that covers: the row stays while signed out, so it can still be managed. */
    val pilotLightHeldHere: Boolean = false,
    /** This phone's purchase renews, which the sign-out question says. */
    val pilotLightRenews: Boolean = false,
    /** Android would pause Ovenlight if left unopened ([UnusedAppPause]). */
    val unusedAppPause: Boolean = false,
    /** Some app's notifications show, which come only through Pilot Light's push ([PushRegistration.showsSwitch], [PushRegistration.alerts]). */
    val appNotificationsShow: Boolean = false,
    /** Opens Android's page for the pause ([UnusedAppPause.open]). */
    val turnOffPausing: () -> Unit = {},
    /** The Pilot Light page, which Back returns from. */
    val pilotLight: @Composable (onBack: () -> Unit) -> Unit = {},
)

/** The Version row's text: the version, and its build too once the row has had five taps. */
internal fun versionRowText(version: String, build: Int, taps: Int) = if (taps < 5) version else "$version ($build)"

/** Settings (SettingsView in LauncherView.swift, and SharedSettings.swift). */
@Composable
fun SettingsView(model: AppModel, pages: SnapshotStateList<SettingsPage>, pilotLightSheet: MutableState<PilotLightSheet?>, onClose: () -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current as? MainActivity
    val nodes = model.nodes
    val memberships by nodes.memberships.membershipsFlow.collectAsState()
    val phases by model.guests.phases.collectAsState()
    val apps by model.registry.appsFlow.collectAsState()
    val iconRevisions by model.registry.iconRevisions.collectAsState()
    val ownerEnabled by nodes.ownerEnabled.collectAsState()
    val nodeState by nodes.owner.state.collectAsState()
    val status by nodes.owner.status.collectAsState()
    val signInStage by nodes.signInStage.collectAsState()
    val noScreenLock by model.lock.noPasscode.collectAsState()
    // Read in every recomposition, not remembered, since the grace window moves with the clock.
    // Reading what coverage takes in recomposes this screen when Play or a computer answers.
    model.pilotLight.purchase.collectAsState().value
    val pilotLightComputers by model.pilotLight.computerStates.collectAsState()
    val pilotLightOnHold by model.pilotLight.onHold.collectAsState()
    val coverage = model.pilotLight.coverage()
    val pilotLightOn = coverage != Coverage.None
    val pilotLightSubscribed = PilotLightStore.onlySubscribed(coverage, pilotLightComputers)
    val notificationsEnabled by model.notificationsEnabled.collectAsState()
    val unusedAppPause by model.unusedAppPause.collectAsState()
    // Read so the pause's line follows a computer's answer about Pilot Light.
    model.push.pilotLightHosts.collectAsState().value
    val turnOffPausing = UnusedAppPause.rememberTurnOff()
    // The store isn't observable, and only this screen changes it.
    var lockAfter by remember { mutableIntStateOf(model.lock.lockAfterSeconds) }
    val state = SettingsState(
        lockAfterSeconds = lockAfter,
        noScreenLock = noScreenLock,
        shared = memberships.map { membership ->
            val theirs = apps.filter { it.membershipID == membership.id }
            // As the launcher's banner says it: a stopped invite shows why. An app already here,
            // invited to again, shows once, as itself.
            val joining = membership.pendingClaims.map { it.invite }.distinctBy { it.invite }.filter { invite -> theirs.none { it.host == invite.host } }.map { invite ->
                invite to phases[JoinKey(invite.invite, membership)]?.stopReason(invite.owner, invite.name)
            }
            SharedOwner(membership.id, membership.ownerName, theirs, joining)
        },
        iconRevisions = iconRevisions,
        icon = { IconDecoder.load(model.registry.iconFile(it)) },
        owner = if (!ownerEnabled) null else OwnerSettings.of(
            nodeState,
            status,
            hasNoAccount = nodes.ownerHasNoAccount,
            deviceName = nodes.deviceName,
            hasFoundApps = apps.any { !it.isShared && it.discovered },
            signInPending = signInStage != NodeManager.SignInStage.None,
        ),
        version = BuildConfig.VERSION_NAME,
        build = BuildConfig.VERSION_CODE,
        setLockAfter = { seconds ->
            model.lock.lockAfterSeconds = seconds
            lockAfter = seconds
        },
        confirm = { reason -> activity?.confirmOwner(reason) ?: false },
        // Straight to choosing a screen lock, or the security settings where that isn't offered.
        setScreenLock = { context.startOrFalse(Intent(DevicePolicyManager.ACTION_SET_NEW_PASSWORD)) || context.startOrFalse(Intent(SystemSettings.ACTION_SECURITY_SETTINGS)) },
        leave = { id -> model.scope.launch { model.guests.leave(id) } },
        useMyOwnComputers = {
            nodes.enableOwner()
            onClose()
        },
        signIn = { url -> model.router.present(RootSheet.Login(url)) },
        approve = { model.router.present(RootSheet.Approve) },
        stopUsingMyOwnComputers = {
            model.scope.launch { nodes.disableOwner() }
            onClose()
        },
        reconnect = { model.scope.launch { nodes.restart() } },
        contactUs = { MailDraft.contactUs(context, nodes).takeUnless { it.send(context) } },
        privacyPolicy = { CustomTabs.open(context, AppLinks.privacyPolicy, model.lifecycle) },
        rate = { StorePage.open(context) },
        notices = { withContext(Dispatchers.IO) { Acknowledgements.notices { context.assets.open(it) } } },
        pilotLightOn = pilotLightOn,
        notificationsOff = !notificationsEnabled,
        pilotLightOnHold = pilotLightOnHold,
        pilotLightSubscribed = pilotLightSubscribed,
        pilotLightHeldHere = coverage == Coverage.Own,
        pilotLightRenews = model.pilotLight.renewsHere,
        unusedAppPause = unusedAppPause,
        appNotificationsShow = apps.any { model.push.showsSwitch(it) && model.push.alerts(it) },
        turnOffPausing = turnOffPausing,
        pilotLight ={ onBack -> PilotLightPage(model, pilotLightSheet, onBack) },
    )
    SettingsScreen(state, onClose, pages)
}

/** The pages of Settings: the list, and Shared with you, Your computers, Acknowledgements or Pilot Light over it. */
enum class SettingsPage { List, Shared, Computers, Acknowledgements, PilotLight }

/** Settings, and Acknowledgements over it, which Back returns from. */
@Composable
fun SettingsScreen(state: SettingsState, onClose: () -> Unit, pages: SnapshotStateList<SettingsPage> = remember { mutableStateListOf(SettingsPage.List) }) {
    // Outlives the slide to Acknowledgements, so coming back keeps the place in the list.
    val scroll = rememberScrollState()
    // Here for the same reason, so the build stays shown until Settings closes.
    val versionTaps = remember { mutableIntStateOf(0) }
    val back: () -> Unit = { if (pages.size > 1) pages.removeAt(pages.lastIndex) else onClose() }
    PageStack(pages) { page ->
        when (page) {
            SettingsPage.List -> SettingsList(state, scroll, versionTaps, onClose, open = { next ->
                // A quick second tap doesn't push it twice.
                if (pages.last() == SettingsPage.List) pages += next
            })
            // Only while it's on top: the last Leave can land after the page was left.
            SettingsPage.Shared -> SharedWithYouScreen(state, onBack = back, gone = { if (pages.last() == SettingsPage.Shared) back() })
            SettingsPage.Computers -> YourComputersScreen(state, onBack = back, gone = { if (pages.last() == SettingsPage.Computers) back() })
            SettingsPage.Acknowledgements -> AcknowledgementsScreen(state.notices, onBack = back)
            SettingsPage.PilotLight -> state.pilotLight(back)
        }
    }
}

private class LockDelay(val seconds: Int, val label: Int)

private val lockDelays = listOf(
    LockDelay(0, R.string.settings_lock_immediately),
    LockDelay(60, R.string.settings_lock_after_1_minute),
    LockDelay(300, R.string.settings_lock_after_5_minutes),
    LockDelay(900, R.string.settings_lock_after_15_minutes),
    LockDelay(LockManager.OFF, R.string.settings_lock_off),
)

@Composable
private fun SettingsList(state: SettingsState, scroll: ScrollState, versionTaps: MutableIntState, onClose: () -> Unit, open: (SettingsPage) -> Unit) {
    var choosingDelay by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    /** The row asking first, by its name, which the dialog's button repeats. */
    var confirming by remember { mutableStateOf<Int?>(null) }
    var noEmailApp by remember { mutableStateOf<MailDraft?>(null) }
    val primary = MaterialTheme.colorScheme.primary
    GroupedScreen(stringResource(R.string.settings), onBack = onClose, scroll = scroll) {
        // Most rows here have an icon, so every row's text starts in the same column.
        CompositionLocalProvider(LocalIconColumn provides true) {
            Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                SettingsGroup(
                    footer = {
                        if (state.noScreenLock) {
                            Footer(stringResource(R.string.settings_no_screen_lock))
                            TextButton(onClick = state.setScreenLock, modifier = Modifier.padding(horizontal = 4.dp)) {
                                Text(stringResource(R.string.settings_set_screen_lock))
                            }
                        } else {
                            Footer(stringResource(R.string.settings_lock_footer))
                        }
                    },
                ) {
                    row { shape ->
                        SettingsRow(
                            shape, stringResource(R.string.settings_require_screen_lock), icon = R.drawable.ic_lock,
                            value = lockDelays.firstOrNull { it.seconds == state.lockAfterSeconds }?.let { stringResource(it.label) },
                            onClick = { choosingDelay = true },
                        )
                    }
                }
                // Second, so it's in view: a paused Ovenlight misses what Pilot Light sends.
                UnusedAppPause.line(state.unusedAppPause, state.pilotLightOn, state.notificationsOff, state.appNotificationsShow)?.let { UnusedAppPauseGroup(it.text(), state.turnOffPausing) }
                if (state.shared.isNotEmpty()) {
                    SettingsGroup {
                        row { shape ->
                            SettingsRow(
                                shape, stringResource(R.string.settings_shared_with_you), icon = R.drawable.ic_group,
                                supporting = ConnectionCopy.sharedSummary(LocalContext.current, state.shared.map { it.ownerName }),
                                onClick = { open(SettingsPage.Shared) },
                            )
                        }
                    }
                }
                val owner = state.owner
                if (owner == null) {
                    SettingsGroup(footer = { Footer(stringResource(R.string.settings_use_my_own_computers_footer)) }) {
                        row { shape -> SettingsRow(shape, stringResource(R.string.use_my_own_computers), color = primary, leading = { Icon(painterResource(R.drawable.ic_lan), contentDescription = null, tint = primary) }, onClick = state.useMyOwnComputers) }
                    }
                    if (state.pilotLightHeldHere || state.pilotLightOnHold) PilotLightGroup(state) { open(SettingsPage.PilotLight) }
                } else {
                    OwnerGroups(owner, state, confirm = { confirming = it }, onComputers = { open(SettingsPage.Computers) }, onPilotLight = { open(SettingsPage.PilotLight) })
                }
                SettingsGroup(header = stringResource(R.string.settings_support)) {
                    row { shape ->
                        SettingsRow(shape, stringResource(R.string.contact_us), icon = R.drawable.ic_mail, onClick = { noEmailApp = state.contactUs() })
                    }
                    row { shape -> SettingsRow(shape, stringResource(R.string.rate_ovenlight), icon = R.drawable.ic_star, onClick = state.rate) }
                    row { shape -> SettingsRow(shape, stringResource(R.string.settings_privacy_policy), icon = R.drawable.ic_privacy_tip, onClick = state.privacyPolicy) }
                    row { shape -> SettingsRow(shape, stringResource(R.string.settings_acknowledgements), icon = R.drawable.ic_description, onClick = { open(SettingsPage.Acknowledgements) }) }
                }
                SettingsGroup {
                    row { shape ->
                        // Taps with no click action and no ripple, so TalkBack reads the row as text, not a button.
                        Box(Modifier.pointerInput(Unit) { detectTapGestures { versionTaps.intValue++ } }) {
                            SettingsRow(shape, stringResource(R.string.settings_version), supporting = versionRowText(state.version, state.build, versionTaps.intValue))
                        }
                    }
                }
            }
        }
    }

    if (choosingDelay) {
        val offReason = stringResource(R.string.settings_lock_off_reason)
        AlertDialog(
            onDismissRequest = { choosingDelay = false },
            title = { Text(stringResource(R.string.settings_require_screen_lock)) },
            text = {
                // Scrolls when large text in landscape leaves too little height.
                Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                    for (delay in lockDelays) {
                        val selected = delay.seconds == state.lockAfterSeconds
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = selected, role = Role.RadioButton) {
                                choosingDelay = false
                                // Off asks first, so someone handed the unlocked phone can't turn the lock off.
                                if (!selected) scope.launch { if (delay.seconds != LockManager.OFF || state.confirm(offReason)) state.setLockAfter(delay.seconds) }
                            },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selected, onClick = null)
                            Spacer(Modifier.width(16.dp))
                            Text(stringResource(delay.label), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosingDelay = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    confirming?.let { row ->
        Confirmation(
            stringResource(if (row == R.string.settings_sign_out) R.string.settings_sign_out_title else R.string.settings_stop_using_title),
            signOutDetail(state.pilotLightRenews, state.pilotLightOnHold), stringResource(row),
            onDismiss = { confirming = null }, action = state.stopUsingMyOwnComputers,
        )
    }
    noEmailApp?.let { NoEmailAppDialog(it, onDismiss = { noEmailApp = null }) }
}

/**
 * Shared with you: a group for each person who shared, with their apps, the invites still
 * joining, and Leave, which takes all of that person's apps at once. When the last person is
 * left, the page goes ([gone]), and so does its row in Settings.
 */
@Composable
private fun SharedWithYouScreen(state: SettingsState, onBack: () -> Unit, gone: () -> Unit) {
    var leaving by remember { mutableStateOf<SharedOwner?>(null) }
    if (state.shared.isEmpty()) LaunchedEffect(Unit) { gone() }
    val error = MaterialTheme.colorScheme.error
    val joining = stringResource(R.string.settings_joining)
    GroupedScreen(stringResource(R.string.settings_shared_with_you), onBack = onBack, scroll = rememberScrollState()) {
        Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
            for ((index, owner) in state.shared.withIndex()) {
                key(owner.membershipID) {
                    SettingsGroup(header = owner.ownerName, footer = if (index == state.shared.lastIndex) ({ Footer(stringResource(R.string.settings_shared_footer)) }) else null) {
                        for (app in owner.apps) {
                            row(app.id) { shape ->
                                SettingsRow(shape, app.name, leading = { AppIconView(app, rememberIcon(app, state.iconRevisions[app.id] ?: 0, state.icon), 40.dp) })
                            }
                        }
                        for ((invite, stopped) in owner.joining) {
                            row(invite.invite) { shape ->
                                // As the join screens draw an app not here yet.
                                val preview = remember(invite.invite) { WebApp(name = invite.name, startURL = invite.appURL) }
                                SettingsRow(shape, invite.name, supporting = stopped ?: joining, leading = { AppIconView(preview, image = null, size = 40.dp) })
                            }
                        }
                        if (owner.apps.isEmpty() && owner.joining.isEmpty()) {
                            row("joining") { shape -> SettingsRow(shape, joining, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                        // In the apps' column, so every name in the group starts in the same place.
                        row("leave") { shape ->
                            SettingsRow(
                                shape, ConnectionCopy.leaveApps(owner.ownerName), color = error,
                                leading = { Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { Icon(painterResource(R.drawable.ic_logout), contentDescription = null, tint = error) } },
                                onClick = { leaving = owner },
                            )
                        }
                    }
                }
            }
        }
    }
    leaving?.let { owner ->
        LeaveConfirmation(owner.ownerName, onDismiss = { leaving = null }) { state.leave(owner.membershipID) }
    }
}

/**
 * The owner's computers: before signing in, only the way in. Signed in, one row with the account
 * or the state, which opens Your computers ([OwnerSettings.hasPage]). In between, the state with
 * whatever applies to it. A guest never sees any of it.
 */
@Composable
private fun OwnerGroups(owner: OwnerSettings, state: SettingsState, confirm: (Int) -> Unit, onComputers: () -> Unit, onPilotLight: () -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    // Every row has an icon, so their text lines up.
    @Composable
    fun icon(drawable: Int) = Icon(painterResource(drawable), contentDescription = null, tint = primary)
    SettingsGroup {
        val login = (owner.state as? NodeState.NeedsLogin)?.url
        if (login != null) {
            row { shape -> SettingsRow(shape, stringResource(R.string.sign_in_to_your_computers), color = primary, leading = { icon(R.drawable.ic_lan) }, onClick = { state.signIn(login) }) }
        } else {
            row { shape ->
                SettingsRow(
                    shape, stringResource(R.string.settings_your_computers), icon = R.drawable.ic_computer,
                    supporting = owner.connectedAs?.let { stringResource(R.string.settings_connected_as, it) } ?: owner.summary,
                    onClick = if (owner.hasPage) onComputers else null,
                )
            }
            if (!owner.hasPage) {
                if (owner.state == NodeState.AwaitingApproval) {
                    row { shape -> SettingsRow(shape, stringResource(R.string.approve_this_phone), color = primary, leading = { icon(R.drawable.ic_verified_user) }, onClick = state.approve) }
                }
                if (owner.state.offersReconnect(signedIn = !owner.hasNoAccount, owner.signInPending)) {
                    row { shape -> SettingsRow(shape, stringResource(R.string.settings_reconnect), color = primary, leading = { icon(R.drawable.ic_lan) }, onClick = state.reconnect) }
                }
                // An account at a sign-in Tailscale took, so an owner is never left without a way out.
                if (!owner.hasNoAccount) row { shape -> SignOutRow(shape) { confirm(R.string.settings_sign_out) } }
            }
        }
        // While no account is signed in, Use my own computers can still be taken back.
        if (owner.hasNoAccount) {
            val stop = R.string.settings_stop_using_my_own_computers
            row { shape ->
                SettingsRow(shape, stringResource(stop), color = primary, leading = { icon(R.drawable.ic_logout) }, onClick = { if (owner.hasFoundApps) confirm(stop) else state.stopUsingMyOwnComputers() })
            }
        }
    }
    PilotLightGroup(state, onPilotLight)
}

/** The Pilot Light row, in its own group: an owner's, or a signed-out phone's that holds a purchase or one paused or on hold. */
@Composable
private fun PilotLightGroup(state: SettingsState, onClick: () -> Unit) {
    SettingsGroup {
        row { shape ->
            SettingsRow(
                shape, stringResource(R.string.settings_pilot_light), icon = R.drawable.ic_local_fire_department,
                supporting = when {
                    !state.pilotLightOn -> if (state.pilotLightOnHold) stringResource(R.string.settings_pilot_light_on_hold) else null
                    state.notificationsOff -> stringResource(R.string.settings_pilot_light_notifications_off)
                    state.pilotLightSubscribed -> stringResource(R.string.settings_pilot_light_subscribed)
                    else -> stringResource(R.string.settings_pilot_light_on)
                },
                onClick = onClick,
            )
        }
    }
}

/**
 * Every sign-out question's detail: what goes, then, while this phone's purchase [renews], that
 * it goes on, or while this account's is paused or on hold ([onHold]), that it may renew later.
 */
@Composable
internal fun signOutDetail(renews: Boolean, onHold: Boolean): String {
    val detail = stringResource(R.string.settings_sign_out_detail)
    val pilotLight = when {
        renews -> R.string.settings_sign_out_renewing
        onHold -> R.string.settings_sign_out_on_hold
        else -> return detail
    }
    return "$detail ${stringResource(pilotLight)}"
}

@Composable
private fun SignOutRow(shape: Shape, onClick: () -> Unit) {
    val error = MaterialTheme.colorScheme.error
    SettingsRow(
        shape, stringResource(R.string.settings_sign_out), color = error,
        leading = { Icon(painterResource(R.drawable.ic_logout), contentDescription = null, tint = error) }, onClick = onClick,
    )
}

/**
 * Your computers, for a signed-in owner: the connection in detail, the one part of Settings that
 * names Tailscale, then Approve this phone while it waits, Reconnect where it's offered, and Sign
 * out, which asks first. When the account goes (signed out, or at a sign-in), the page goes ([gone]).
 */
@Composable
private fun YourComputersScreen(state: SettingsState, onBack: () -> Unit, gone: () -> Unit) {
    val owner = state.owner?.takeIf { it.hasPage }
    if (owner == null) LaunchedEffect(Unit) { gone() }
    var signingOut by remember { mutableStateOf(false) }
    val primary = MaterialTheme.colorScheme.primary
    @Composable
    fun icon(drawable: Int) = Icon(painterResource(drawable), contentDescription = null, tint = primary)
    GroupedScreen(stringResource(R.string.settings_your_computers), onBack = onBack, scroll = rememberScrollState()) {
        // As on Settings: the action rows' icons put every row's text in one column.
        if (owner != null) CompositionLocalProvider(LocalIconColumn provides true) {
            Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                SettingsGroup {
                    row { shape -> SettingsRow(shape, stringResource(R.string.settings_status), supporting = owner.summary) }
                    owner.account?.let { account -> row { shape -> SettingsRow(shape, stringResource(R.string.settings_tailscale_account), supporting = account.loginName) } }
                    owner.tailnet?.let { tailnet -> row { shape -> SettingsRow(shape, stringResource(R.string.settings_tailnet), supporting = tailnet) } }
                    row { shape -> SettingsRow(shape, stringResource(R.string.settings_this_phone), supporting = owner.deviceName) }
                }
                if (owner.state == NodeState.AwaitingApproval) {
                    SettingsGroup {
                        row { shape -> SettingsRow(shape, stringResource(R.string.approve_this_phone), color = primary, leading = { icon(R.drawable.ic_verified_user) }, onClick = state.approve) }
                    }
                }
                // A connection can say Connected and carry nothing, and this restart works then too.
                if (owner.state.offersReconnect(signedIn = !owner.hasNoAccount, owner.signInPending)) {
                    SettingsGroup(footer = { Footer(stringResource(R.string.settings_reconnect_footer)) }) {
                        row { shape -> SettingsRow(shape, stringResource(R.string.settings_reconnect), color = primary, leading = { icon(R.drawable.ic_lan) }, onClick = state.reconnect) }
                    }
                }
                SettingsGroup {
                    row { shape -> SignOutRow(shape) { signingOut = true } }
                }
            }
        }
    }
    if (signingOut) {
        Confirmation(
            stringResource(R.string.settings_sign_out_title), signOutDetail(state.pilotLightRenews, state.pilotLightOnHold), stringResource(R.string.settings_sign_out),
            onDismiss = { signingOut = false }, action = state.stopUsingMyOwnComputers,
        )
    }
}

/** The licenses of everything Ovenlight ships, one selectable paragraph each (AcknowledgementsView in Support.swift). */
@Composable
private fun AcknowledgementsScreen(notices: suspend () -> String?, onBack: () -> Unit) {
    // Read off the main thread: the text runs to thousands of lines.
    val paragraphs by produceState(emptyList<String>()) { value = Acknowledgements.paragraphs(notices()) }
    val style = MaterialTheme.typography.bodySmall
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val space = remember(style, density) { with(density) { (measurer.measure("0".repeat(10), style).size.width / 10f).toSp() } }
    GroupedScreen(stringResource(R.string.settings_acknowledgements), onBack = onBack) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(paragraphs) { paragraph ->
                SelectionContainer {
                    val heading = Acknowledgements.heading(paragraph)
                    if (heading != null) {
                        Text(heading, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp).semantics { heading() })
                    } else {
                        // Each line, or lines run on (Acknowledgements.reflow), its own paragraph, indented by its
                        // spaces, so it wraps under its own text. A paragraph style starts a new line by itself.
                        val texts = remember(paragraph, space) {
                            Acknowledgements.stops(paragraph).map { lines ->
                                buildAnnotatedString {
                                    for ((indent, line) in lines) {
                                        withStyle(ParagraphStyle(textIndent = TextIndent(space * indent, space * indent))) { append(Acknowledgements.unbroken(line)) }
                                    }
                                }
                            }
                        }
                        Column(Modifier.padding(horizontal = 16.dp)) { for (text in texts) Text(text, style = style) }
                    }
                }
            }
        }
    }
}

/**
 * A full-screen destination on the grouped background, which its top app bar shares, with a
 * back arrow (or [navigationIcon]) and [actions]. With [scroll] the content scrolls in a
 * centered column; without, it gets the bars' padding and scrolls itself. [refresh] adds a pull
 * to refresh, and Refresh on the title for TalkBack, which can't pull, one swipe past Back: an
 * action shows only on what it lands on. [actions] gets the same refresh, for an overflow menu
 * that keyboards and Switch Access reach. The title also names the pane for TalkBack, since it
 * replaces another screen in the same window. [bottomBar], with [scroll], is pinned under the
 * content ([PinnedBar]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupedScreen(
    title: String,
    onBack: () -> Unit,
    scroll: ScrollState? = null,
    @DrawableRes navigationIcon: Int = R.drawable.ic_arrow_back,
    navigationLabel: String = stringResource(R.string.back),
    actions: @Composable RowScope.(refresh: () -> Unit) -> Unit = {},
    refresh: (suspend () -> Unit)? = null,
    paneTitle: String = title,
    bottomBar: (@Composable ColumnScope.() -> Unit)? = null,
    /** The pinned [bottomBar] has [PinnedBar]'s hairline edge. */
    pinnedEdge: Boolean = false,
    content: @Composable (PaddingValues) -> Unit,
) {
    val background = LocalOvenColors.current.groupedBackground
    val pinned = bottomBar.takeIf { scroll != null && pinsBar() }
    val direction = LocalLayoutDirection.current
    // A page coming back keeps its place in [scroll], and its bar starts as tinted as that leaves it.
    // Only the first composition uses the place, so it's read unobserved: scrolling doesn't compose the screen again.
    val barHeight = with(LocalDensity.current) { TopAppBarDefaults.TopAppBarExpandedHeight.toPx() }
    val place = Snapshot.withoutReadObservation { scroll?.value ?: 0 }
    val bar = TopAppBarDefaults.pinnedScrollBehavior(
        rememberTopAppBarState(initialHeightOffsetLimit = -barHeight, initialContentOffset = -place.toFloat()),
    )
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    val onRefresh = {
        scope.launch {
            refreshing = true
            try {
                refresh?.invoke()
            } finally {
                refreshing = false
            }
        }
        Unit
    }
    val refreshLabel = stringResource(R.string.refresh)
    Scaffold(
        modifier = Modifier.nestedScroll(bar.nestedScrollConnection).semantics { this.paneTitle = paneTitle },
        containerColor = background,
        topBar = {
            TopAppBar(
                title = {
                    Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = if (refresh == null) Modifier else Modifier.semantics { customActions = listOf(CustomAccessibilityAction(refreshLabel) { onRefresh(); true }) })
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(navigationIcon), contentDescription = navigationLabel)
                    }
                },
                actions = { actions(onRefresh) },
                colors = scrollingBarColors(background),
                scrollBehavior = bar,
            )
        },
        bottomBar = { if (pinned != null && scroll != null) PinnedBar(scroll, background, edge = pinnedEdge, pinned) },
    ) { bars ->
        // Clear of a navigation bar or cutout at the side, in landscape.
        val start = bars.calculateStartPadding(direction)
        val end = bars.calculateEndPadding(direction)
        val top = bars.calculateTopPadding()
        if (scroll == null) {
            val bottom = bars.calculateBottomPadding() + 16.dp
            if (refresh == null) return@Scaffold content(PaddingValues(start = start, top = top + 8.dp, end = end, bottom = bottom))
            // Below the bar, where the pull's indicator shows.
            return@Scaffold PullToRefreshBox(refreshing, onRefresh, Modifier.fillMaxSize().padding(top = top), contentAlignment = Alignment.TopCenter) {
                content(PaddingValues(start = start, top = 8.dp, end = end, bottom = bottom))
            }
        }
        // The keyboard shrinks the scrolling area, so the field being typed in scrolls into view above it.
        // A pinned bar ends it too, so what scrolls into view is never under the bar.
        val modifier = Modifier.fillMaxSize().consumeWindowInsets(bars).imePadding().padding(start = start, top = top, end = end, bottom = if (pinned != null) bars.calculateBottomPadding() else 0.dp)
        val column = @Composable {
            Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().verticalScroll(scroll).padding(horizontal = 16.dp)) {
                Spacer(Modifier.height(8.dp))
                content(PaddingValues())
                if (bottomBar != null && pinned == null) Column(Modifier.padding(top = 24.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, content = bottomBar)
                Spacer(Modifier.height(if (pinned != null) 24.dp else bars.calculateBottomPadding() + 24.dp))
            }
        }
        if (refresh == null) return@Scaffold Box(modifier, contentAlignment = Alignment.TopCenter) { column() }
        PullToRefreshBox(refreshing, onRefresh, modifier, contentAlignment = Alignment.TopCenter) { column() }
    }
}

/**
 * A screen's purchase or "done, open it" action, pinned under its scrolling content, above the
 * navigation bar: on the page's [background], a step deeper while content passes beneath, as the
 * top bar does ([scrollingBarColors]), and with an [edge], a hairline then, so text it cuts reads
 * as passing under it. [content] sets its own padding.
 */
@Composable
internal fun PinnedBar(scroll: ScrollState, background: Color, edge: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val color by animateColorAsState(if (scroll.canScrollForward) MaterialTheme.colorScheme.surfaceContainerHigh else background, label = "bar")
    val hairline by animateFloatAsState(if (edge && scroll.canScrollForward) 1f else 0f, label = "edge")
    Box(Modifier.fillMaxWidth().background(color).navigationBarsPadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, content = content)
        if (edge) HorizontalDivider(Modifier.fillMaxWidth(), thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = hairline))
    }
}

/**
 * Below accessibility text sizes and with the height of a phone held upright: at 1.5 and over, or
 * in landscape or a short split screen, a pinned bar would take much of the window, so it ends the
 * scroll instead.
 */
@Composable
internal fun pinsBar(): Boolean {
    val density = LocalDensity.current
    return density.fontScale < 1.5f && with(density) { LocalWindowInfo.current.containerSize.height.toDp() } >= PINNED_BAR_MIN_HEIGHT_DP.dp
}

/** The least window height, in dp, a pinned bar keeps its place in. */
internal const val PINNED_BAR_MIN_HEIGHT_DP = 480

/**
 * A top app bar's colors on [background], a step deeper once content scrolls under it, as
 * Material's bars do on surface. The grouped background is already surfaceContainer, so it's High.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun scrollingBarColors(background: Color) =
    TopAppBarDefaults.topAppBarColors(containerColor = background, scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh)

/**
 * Collects a group's rows, so each can take its place's shape. A row of a list that can change
 * under it takes a [key], so what it remembers, like an open menu, stays with it.
 */
internal class GroupRows {
    val rows = mutableListOf<Pair<Any?, @Composable (Shape) -> Unit>>()

    fun row(key: Any? = null, content: @Composable (Shape) -> Unit) {
        rows += key to content
    }
}

/**
 * A group of rows as Material 3 Expressive segments them, as Android 16's own Settings does:
 * round outer corners, small inner ones and a 2 dp gap. Material3 1.4.0 has no
 * SegmentedListItem yet, so it is built from ListItem.
 */
@Composable
internal fun SettingsGroup(header: String? = null, footer: (@Composable () -> Unit)? = null, choices: Boolean = false, rows: GroupRows.() -> Unit) {
    val items = GroupRows().apply(rows).rows
    Column {
        header?.let {
            Text(
                it,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp).semantics { heading() },
            )
        }
        // Rows that are one choice of several read to TalkBack as one group.
        Column(if (choices) Modifier.selectableGroup() else Modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val outer = MaterialTheme.shapes.large
            val inner = MaterialTheme.shapes.extraSmall
            items.forEachIndexed { index, (id, row) -> key(id ?: index) { row(segmentShape(index, items.size, outer, inner)) } }
        }
        footer?.let { Column(Modifier.padding(top = 8.dp)) { it() } }
    }
}

internal fun segmentShape(index: Int, count: Int, outer: CornerBasedShape, inner: CornerBasedShape): Shape {
    val top = if (index == 0) outer else inner
    val bottom = if (index == count - 1) outer else inner
    return inner.copy(topStart = top.topStart, topEnd = top.topEnd, bottomStart = bottom.bottomStart, bottomEnd = bottom.bottomEnd)
}

@Composable
internal fun Footer(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
}

/** A screen whose rows have icons: a row without one keeps the icon's column blank ([SettingsRow]). */
internal val LocalIconColumn = staticCompositionLocalOf { false }

/**
 * One row: a headline, maybe with a value or detail under it, a monochrome icon (or another
 * [leading] view) and a trailing control. A row without [onClick] reads as one element.
 */
@Composable
internal fun SettingsRow(
    shape: Shape,
    headline: String,
    supporting: String? = null,
    /** The row's choice, shown under [headline] and read as its state, so its name is [headline] alone. */
    value: String? = null,
    @DrawableRes icon: Int? = null,
    color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    leading: (@Composable () -> Unit)? = icon?.let { { Icon(painterResource(it), contentDescription = null) } },
    trailing: (@Composable () -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    /** What the long press does, as TalkBack announces it. */
    onLongClickLabel: String? = null,
    /** A row that's selected or not, read as a checkbox; [onClick] toggles it, and without one it can't be. */
    selected: Boolean? = null,
    /** A row that's one choice of several, read as a radio button, in a group of [SettingsGroup]'s choices. */
    picked: Boolean? = null,
    /** A button that can't be pressed now, read as disabled. */
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    val action = when {
        picked != null -> Modifier.selectable(picked, enabled = enabled && onClick != null, role = Role.RadioButton) { onClick?.invoke() }
        selected != null -> Modifier.toggleable(selected, enabled = enabled && onClick != null, role = Role.Checkbox) { onClick?.invoke() }
        onClick != null && onLongClick != null -> Modifier.combinedClickable(enabled = enabled, role = Role.Button, onLongClickLabel = onLongClickLabel, onLongClick = onLongClick, onClick = onClick)
        onClick != null -> Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        else -> Modifier.semantics(mergeDescendants = true) {}
    }
    ListItem(
        headlineContent = { Text(headline, color = color, maxLines = maxLines, overflow = TextOverflow.Ellipsis) },
        modifier = Modifier.clip(shape).then(action).then(if (value != null) Modifier.semantics { stateDescription = value } else Modifier),
        supportingContent = value?.let { { Text(it, Modifier.clearAndSetSemantics {}) } } ?: supporting?.let { { Text(it) } },
        leadingContent = leading ?: if (LocalIconColumn.current) { { Spacer(Modifier.size(24.dp)) } } else null,
        trailingContent = trailing,
        colors = ListItemDefaults.colors(containerColor = LocalOvenColors.current.groupedRow, leadingIconColor = MaterialTheme.colorScheme.onSurfaceVariant),
    )
}
