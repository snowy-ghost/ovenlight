package com.snowyghost.ovenlight

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.text.format.DateFormat
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDialog
import androidx.compose.material3.TimePickerDialogDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay

/** What the Pilot Light screen shows and what its controls do, so tests can drive it without a store. */
data class PilotLightScreenState(
    /** Play's plans, null while they're asked for. */
    val plans: List<PilotLightPlan>? = null,
    /** Why Play couldn't give its plans: it can't take payments on this phone, or can't be reached. */
    val plansProblem: BillingProblem? = null,
    /** Asks Play and the computers again, as opening the screen does. */
    val retry: () -> Unit = {},
    /** Pilot Light covers the owner, bought here or on a computer that has a purchase. */
    val active: Boolean = false,
    /** This phone's Play account has the subscription, which Manage subscription changes. */
    val boughtHere: Boolean = false,
    /** This phone ever bought on Play: Manage subscription shows though Play no longer returns the purchase, on account hold. */
    val boughtOnPlay: Boolean = false,
    val willAutoRenew: Boolean = true,
    val pending: Boolean = false,
    /** This account's subscription is on hold or in a pause: Manage subscription shows, and while nothing else covers, the line to resume it or fix its payment replaces the plans. */
    val onHold: Boolean = false,
    /** A read this opening started is out: a covering answer, once in, replaces the plans. */
    val looking: Boolean = false,
    /** This phone's purchase renews alongside another store's that covers the owner (see [PilotLightStore.twoSubscriptions]). */
    val twoSubscriptions: Boolean = false,
    /** Android blocks Ovenlight's notifications, which Pilot Light's are. */
    val notificationsOff: Boolean = false,
    /** Ovenlight's notification settings in the phone's Settings. */
    val openNotificationSettings: () -> Unit = {},
    /** Android shows the sleep alert: not blocked with the rest, nor its channel alone. */
    val sleepAlertShows: Boolean = true,
    /** The sleep alert's channel in the phone's Settings. */
    val openSleepAlertSettings: () -> Unit = {},
    val computers: Map<String, PilotLightComputer> = emptyMap(),
    /** The computers that didn't answer: their sleep alert shows read-only, since the connector holds it. */
    val away: Set<String> = emptySet(),
    /** Changes a computer's sleep alert to the settings wanted. */
    val changeAlert: (host: String, wanted: SleepAlert) -> Unit = { _, _ -> },
    /** Sleep alerts as changed here, by host, ahead of the computer's answer. */
    val alertsWanted: Map<String, SleepAlert> = emptyMap(),
    /** The connector's words for a change it refused, by host. */
    val alertProblems: Map<String, AlertProblem> = emptyMap(),
    /** A computer's sleep alert sheet closed: the connector's words for a change it refused go with it. */
    val alertSheetClosed: (host: String) -> Unit = {},
    /** The phone's offset from UTC now, in minutes, so quiet hours say when the computer's time differs. */
    val phoneOffset: Int = ZoneId.systemDefault().rules.getOffset(Instant.now()).totalSeconds / 60,
    /** The owner's apps on a computer, by its admin host. */
    val appsOn: (host: String) -> List<String> = { emptyList() },
    /** An app's name, by its slug on a computer. */
    val name: (slug: String, host: String) -> String = { slug, _ -> slug },
    val problem: String? = null,
    val buy: (PilotLightPlan, Activity?) -> Unit = { _, _ -> },
    /** Asks Play again, then calls its argument with what it found to say when nothing else on the screen does. */
    val restore: (found: (String?) -> Unit) -> Unit = { it(null) },
    val manage: () -> Unit = {},
    /** Opens a message to the team in the mail app; the draft when the phone has none. */
    val tellUs: () -> MailDraft? = { null },
    val privacyPolicy: () -> Unit = {},
    val problemShown: () -> Unit = {},
)

/** Settings, Pilot Light: Google Play's plans for it, with terms and restore, under what it does (PilotLightView on iPhone). */
@Composable
fun PilotLightPage(model: AppModel, alertHost: MutableState<String?>, onBack: () -> Unit) {
    val context = LocalContext.current
    val store = model.pilotLight
    val apps by model.registry.appsFlow.collectAsState()
    val machines by model.sharing.machines.collectAsState()
    val plans by store.plans.collectAsState()
    val plansProblem by store.plansProblem.collectAsState()
    val purchase by store.purchase.collectAsState()
    val pending by store.pending.collectAsState()
    val onHold by store.onHold.collectAsState()
    val computers by store.computerStates.collectAsState()
    val away by store.away.collectAsState()
    val alertsWanted by store.alertsWanted.collectAsState()
    val alertProblems by store.alertProblems.collectAsState()
    val notificationsEnabled by model.notificationsEnabled.collectAsState()
    val sleepAlertShows by model.sleepAlertShows.collectAsState()
    val problem by store.problem.collectAsState()
    val looking by store.looking.collectAsState()
    LaunchedEffect(Unit) {
        model.pilotLightOpened()
        model.pilotLightOpen()
    }
    val coverage = store.coverage()
    val state = PilotLightScreenState(
        plans = plans, plansProblem = plansProblem, retry = model::pilotLightOpened,
        active = coverage != Coverage.None, boughtHere = coverage == Coverage.Own, boughtOnPlay = store.boughtOnPlayHere,
        willAutoRenew = purchase?.autoRenewing != false, pending = pending, onHold = onHold, looking = looking,
        twoSubscriptions = PilotLightStore.twoSubscriptions(purchase, computers, Instant.now()), computers = computers, away = away, changeAlert = model::changeSleepAlert,
        alertsWanted = alertsWanted, alertProblems = alertProblems, alertSheetClosed = store::alertSheetClosed,
        notificationsOff = !notificationsEnabled, openNotificationSettings = { RuntimePermissions.openNotificationSettings(context) },
        sleepAlertShows = sleepAlertShows, openSleepAlertSettings = { RuntimePermissions.openNotificationSettings(context, PushChannels.COMPUTERS) },
        appsOn = { host -> machines.firstOrNull { host in it.hosts }?.apps?.map { it.name }.orEmpty() },
        name = { slug, host ->
            machines.firstOrNull { host in it.hosts }?.apps?.firstOrNull { it.slug == slug }?.name
                ?: apps.firstOrNull { !it.isShared && it.slug == slug }?.name ?: slug
        },
        problem = problem,
        buy = store::buy,
        restore = model::pilotLightRestore,
        manage = { PilotLightStore.openManage(context) },
        tellUs = { MailDraft.contactUs(context, model.nodes).copy(subject = PilotLightCopy.CHANNEL).takeUnless { it.send(context) } },
        privacyPolicy = { CustomTabs.open(context, AppLinks.privacyPolicy, model.lifecycle) },
        problemShown = store::problemShown,
    )
    PilotLightScreen(state, onBack, alertHost)
}

@Composable
fun PilotLightScreen(state: PilotLightScreenState, onBack: () -> Unit, alertHost: MutableState<String?> = remember { mutableStateOf(null) }) {
    val activity = LocalActivity.current
    val primary = MaterialTheme.colorScheme.primary
    var noEmailApp by remember { mutableStateOf<MailDraft?>(null) }
    // Back from Play's page, where a cancel turns renewal off, it asks Play again; opening the screen already did.
    val restore by rememberUpdatedState(state.restore)
    // Back from fixing Google Play, say: plans it couldn't give are asked for again.
    val plansProblem by rememberUpdatedState(state.plansProblem)
    val retry by rememberUpdatedState(state.retry)
    var shown by remember { mutableStateOf(false) }
    // What Restore purchases found, for this visit: a return from elsewhere restores too, and says nothing.
    var restored by remember { mutableStateOf<String?>(null) }
    LifecycleResumeEffect(Unit) {
        if (shown) {
            restore {}
            if (plansProblem != null) retry()
        } else {
            shown = true
        }
        onPauseOrDispose {}
    }
    GroupedScreen(PilotLightCopy.CHANNEL, onBack = onBack, scroll = rememberScrollState()) {
        Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
            // A subscriber's status and computers come first, then what Pilot Light does. A purchase still pending says so in its place.
            val subscribed = state.active && !state.pending
            val canManage = state.boughtHere || state.boughtOnPlay || state.onHold
            // Set not to renew: the one way to hear why, with no accounts.
            val asksWhyLeaving = state.boughtHere && !state.willAutoRenew
            if (subscribed) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Play's purchase never says which base plan it's on, so no plan line follows.
                    Text(PilotLightCopy.ON, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 16.dp).semantics { heading() })
                    if (state.onHold) Footer(PilotLightCopy.ON_HOLD_COVERED)
                    if (state.twoSubscriptions) Footer(PilotLightCopy.TWO_SUBSCRIPTIONS)
                    // Manage subscription opens Play's page, which only a Play purchase is on.
                    if (!state.boughtHere) Footer(PilotLightCopy.MANAGED_ELSEWHERE)
                    if (canManage) FilledTonalButton(onClick = state.manage, modifier = Modifier.padding(start = 16.dp, top = 4.dp)) { Text(PilotLightCopy.MANAGE) }
                    if (asksWhyLeaving) TextButton(onClick = { noEmailApp = state.tellUs() }, modifier = Modifier.padding(horizontal = 4.dp)) { Text(PilotLightCopy.TELL_US) }
                    // The sleep alert's channel only while some computer's alert is on, or may be: one not heard from this launch, remembered from an earlier one. One turned off, or too old to have one, is the person's choice.
                    NotificationsBlocked(state, alertOn = state.computers.values.any { (it as? PilotLightComputer.Status)?.status?.let { status -> status.sleepAlert?.on ?: (status.answered == null) } == true })
                }
                Computers(state, alertHost)
            }
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(painterResource(R.drawable.ic_local_fire_department), contentDescription = null, tint = primary, modifier = Modifier.size(40.dp))
                Text(PilotLightCopy.HEADLINE, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
            }
            if (subscribed) {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(PilotLightCopy.HOW_IT_WORKS, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                    for (line in PilotLightCopy.howItWorks) Text(line, style = MaterialTheme.typography.bodyMedium)
                }
            } else {
                Column {
                    PilotLightCopy.pitch.zip(pitchIcons) { (title, detail), icon ->
                        ListItem(
                            headlineContent = { Text(title) },
                            supportingContent = { Text(detail) },
                            leadingContent = { Icon(painterResource(icon), contentDescription = null, tint = primary) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                }
            }
            if (!subscribed) {
                // The computers and what they missed this week come before the plans that would have caught it.
                Computers(state, alertHost)
                if (state.looking && !state.pending) Footer(ConnectionCopy.lookingFor(owner = null))
                when {
                    state.pending -> Footer(PilotLightCopy.PENDING)
                    // Off only once the computers have answered: another purchase may still cover.
                    state.onHold -> if (!state.looking) Footer(PilotLightCopy.ON_HOLD)
                    state.plansProblem == BillingProblem.Unavailable -> Footer(PilotLightCopy.UNAVAILABLE)
                    state.plansProblem == BillingProblem.NotSold -> Footer(PilotLightCopy.NOT_SOLD)
                    state.plansProblem != null -> Column {
                        val problem = if (state.plansProblem == BillingProblem.Offline) BillingProblem.Offline.message else PilotLightCopy.PLANS_FAILED
                        // Said once: a restore that found the same says it below, as TalkBack hears it.
                        if (restored != problem) Footer(problem)
                        TextButton(onClick = state.retry, modifier = Modifier.padding(horizontal = 4.dp)) { Text(stringResource(R.string.try_again)) }
                    }
                    else -> Unit
                }
            }
            // By what Pilot Light does, above the plans.
            Footer(PilotLightCopy.FOOTNOTE)
            // Not beside a computer's warning that it reached the line, which says the same.
            if (state.computers.values.none { it is PilotLightComputer.Status && PilotLightCopy.warnsOfPhoneLimit(it.status, Instant.now()) }) Footer(PilotLightCopy.PHONES)
            if (!state.active && !state.pending && !state.onHold && state.plansProblem == null) {
                if (state.plans == null) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally)) else Plans(state.plans) { plan -> state.buy(plan, activity) }
            }
            Column(Modifier.padding(horizontal = 4.dp)) {
                // A subscriber has these by the status at the top, and nothing to restore.
                if (!subscribed) {
                    if (canManage) TextButton(onClick = state.manage) { Text(PilotLightCopy.MANAGE) }
                    if (asksWhyLeaving) TextButton(onClick = { noEmailApp = state.tellUs() }) { Text(PilotLightCopy.TELL_US) }
                    TextButton(onClick = {
                        restored = null
                        state.restore { restored = it }
                    }) { Text(PilotLightCopy.RESTORE) }
                    restored?.let {
                        Text(
                            it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
                TextButton(onClick = state.privacyPolicy) { Text(stringResource(R.string.settings_privacy_policy)) }
            }
        }
    }
    noEmailApp?.let { NoEmailAppDialog(it, onDismiss = { noEmailApp = null }) }
    state.problem?.let { problem ->
        AlertDialog(
            onDismissRequest = state.problemShown,
            title = { Text(PilotLightCopy.COULDNT_SUBSCRIBE) },
            text = { DialogText(problem) },
            confirmButton = { TextButton(onClick = state.problemShown) { Text(stringResource(R.string.ok)) } },
        )
    }
}

/** Beside [PilotLightCopy.pitch]'s rows, in order. */
private val pitchIcons = listOf(R.drawable.ic_history, R.drawable.ic_person_add, R.drawable.ic_notifications, R.drawable.ic_computer)

/** Play's plans, the first chosen, with what each costs and Subscribe. */
@Composable
private fun Plans(plans: List<PilotLightPlan>, buy: (PilotLightPlan) -> Unit) {
    var chosen by remember(plans) { mutableStateOf(plans.firstOrNull()) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            plans.forEachIndexed { index, plan ->
                val shape = segmentShape(index, plans.size, MaterialTheme.shapes.large, MaterialTheme.shapes.extraSmall)
                ListItem(
                    headlineContent = { Text(PilotLightCopy.plan(plan.basePlan)) },
                    modifier = Modifier.clip(shape).selectable(selected = plan == chosen, role = Role.RadioButton) { chosen = plan },
                    supportingContent = { Text(PilotLightCopy.terms(plan)) },
                    leadingContent = { RadioButton(selected = plan == chosen, onClick = null) },
                    colors = ListItemDefaults.colors(containerColor = LocalOvenColors.current.groupedRow),
                )
            }
        }
        chosen?.let { plan ->
            Button(onClick = { buy(plan) }, modifier = Modifier.fillMaxWidth()) {
                Text(if (plan.trial != null) PilotLightCopy.TRY_FREE else PilotLightCopy.SUBSCRIBE)
            }
        }
    }
}

/**
 * Each of the owner's computers: one too old for Pilot Light, or with what the relay holds
 * back from it (see [PilotLightCopy.warning]), by its apps, its Sleep alert row while Pilot
 * Light is on, and each app's counts of what it missed, then one line to give the owner's agent.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Computers(state: PilotLightScreenState, alertHost: MutableState<String?>) {
    val context = LocalContext.current
    val hosts = state.computers.keys.sorted()
    if (hosts.isEmpty()) return
    val is24Hour = DateFormat.is24HourFormat(context)
    // Held on the Settings sheet, so the lock, which takes the screen apart, keeps the sheet open.
    var sheetFor by alertHost
    // With more than one, each row says which computer it's for.
    val alerting = hosts.filter { state.active && (state.computers[it] as? PilotLightComputer.Status)?.status?.sleepAlert != null }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        for (host in hosts) {
            when (val computer = state.computers[host]) {
                PilotLightComputer.TooOld -> Warning(PilotLightCopy.tooOld(state.appsOn(host)), Modifier.padding(horizontal = 16.dp))
                is PilotLightComputer.Status -> {
                    PilotLightCopy.warning(computer.status, state.appsOn(host), Instant.now(), state.phoneOffset, is24Hour)?.let { Warning(it, Modifier.padding(horizontal = 16.dp)) }
                    computer.status.sleepAlert?.takeIf { host in alerting }?.let { alert ->
                        SettingsGroup(header = PilotLightCopy.computerFirst(computer.status.computer, state.appsOn(host)).takeIf { alerting.size > 1 }) {
                            row { shape ->
                                SettingsRow(
                                    shape, PilotLightCopy.SLEEP_ALERT, supporting = PilotLightCopy.sleepAlert(alert, is24Hour, watched = computer.status.watched, shows = state.sleepAlertShows), icon = R.drawable.ic_notifications,
                                    onClick = { sheetFor = host },
                                )
                            }
                        }
                    }
                }
                null -> {}
            }
        }
        val apps = hosts.flatMap { host -> (state.computers[host] as? PilotLightComputer.Status)?.status?.apps.orEmpty().map { host to it } }
        // What each computer's apps missed, under one heading: an app that missed nothing has no row.
        val rows = apps.map { (host, counts) -> state.name(counts.slug, host) to PilotLightCopy.counts(counts) }.filter { it.second.isNotEmpty() }
        // The apps to ask the owner's agent about, while Pilot Light is off, leaving out any whose
        // notifications were refused this week, which already sends them.
        val sendNone = apps.filter { (_, counts) -> !state.active && counts.refused == 0 }.map { (host, counts) -> state.name(counts.slug, host) }
        if (hosts.any { state.computers[it] is PilotLightComputer.Status }) {
            Column(Modifier.padding(horizontal = 16.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(PilotLightCopy.MISSED, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                    if (rows.isEmpty()) Text(PilotLightCopy.NOTHING_MISSED, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    for ((name, lines) in rows) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(name, style = MaterialTheme.typography.titleSmall)
                            for (line in lines) Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (sendNone.isNotEmpty()) {
                    var copied by remember(sendNone) { mutableStateOf(false) }
                    // Back to Copy a line, so a second copy is announced again.
                    LaunchedEffect(copied) { if (copied) { delay(2.seconds); copied = false } }
                    Spacer(Modifier.height(24.dp))
                    Text(PilotLightCopy.agentOffer(sendNone), style = MaterialTheme.typography.bodyMedium)
                    // Tonal, since an outline in the dark scheme stays under 3:1 against the page.
                    FilledTonalButton(
                        onClick = {
                            context.getSystemService(ClipboardManager::class.java)
                                .setPrimaryClip(ClipData.newPlainText(PilotLightCopy.COPY_LINE, PilotLightCopy.agentLine(sendNone)))
                            copied = true
                        },
                        // Names its apps; once copied, it reads Copied.
                        modifier = Modifier.padding(top = 12.dp).semantics { if (!copied) contentDescription = PilotLightCopy.copyLineAbout(sendNone) },
                    ) {
                        Icon(painterResource(if (copied) R.drawable.ic_check else R.drawable.ic_content_copy), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        // Announced as it turns to Copied (not as it turns back), which Android 12 and earlier don't confirm.
                        Text(if (copied) PilotLightCopy.COPIED else PilotLightCopy.COPY_LINE, Modifier.semantics { if (copied) liveRegion = LiveRegionMode.Polite })
                    }
                }
            }
        }
    }
    // Only while Pilot Light is on and the computer has its sleep alert; one that closed for
    // losing either stays closed when it comes back.
    val shown = sheetFor?.takeIf { state.active && (state.computers[it] as? PilotLightComputer.Status)?.status?.sleepAlert != null }
    LaunchedEffect(shown) { if (shown == null) sheetFor = null }
    shown?.let { host ->
        // However it closes, the screen leaving included.
        DisposableEffect(host) { onDispose { state.alertSheetClosed(host) } }
        val status = (state.computers[host] as? PilotLightComputer.Status)?.status ?: return@let
        val alert = status.sleepAlert ?: return@let
        ModalBottomSheet(onDismissRequest = { sheetFor = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), dragHandle = { SheetDragHandle() }) {
            SleepAlertSheet(
                PilotLightCopy.computer(status.computer, state.appsOn(host)), PilotLightCopy.computerFirst(status.computer, state.appsOn(host)),
                state.alertsWanted[host] ?: alert, state.alertProblems[host], away = host in state.away, phoneOffset = state.phoneOffset, is24Hour = is24Hour,
                blocked = { NotificationsBlocked(state, alertOn = (state.alertsWanted[host] ?: alert).on) },
                take = { state.changeAlert(host, it) },
            )
        }
    }
}

/**
 * Notifications off for Ovenlight in Android's settings, or the sleep alert's channel while
 * [alertOn], with the way to turn them on.
 */
@Composable
private fun NotificationsBlocked(state: PilotLightScreenState, alertOn: Boolean) {
    val (warning, open) = when {
        state.notificationsOff -> PilotLightCopy.NOTIFICATIONS_OFF to state.openNotificationSettings
        !state.sleepAlertShows && alertOn -> PilotLightCopy.SLEEP_ALERT_BLOCKED to state.openSleepAlertSettings
        else -> return
    }
    Column {
        Warning(warning, Modifier.padding(horizontal = 16.dp))
        TextButton(onClick = open, modifier = Modifier.padding(horizontal = 4.dp)) { Text(stringResource(R.string.open_settings)) }
    }
}

/**
 * A computer's sleep alert: the switch, with why it's on or off while the owner never set it,
 * and while it's on, quiet hours, in the computer's own time. [shown]: as changed here, ahead
 * of the computer's answer, and [problem]: why the last change didn't take. Read-only while
 * the computer can't be reached, since its connector holds them, though [blocked], notifications
 * turned off with the way to Android's settings, stays on.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SleepAlertSheet(
    computer: String, computerFirst: String, shown: SleepAlert, problem: AlertProblem?, away: Boolean, phoneOffset: Int, is24Hour: Boolean,
    blocked: @Composable () -> Unit, take: (SleepAlert) -> Unit,
) {
    // The end of the window being picked: true for From.
    var picking by remember { mutableStateOf<Boolean?>(null) }
    val rowColors = ListItemDefaults.colors(containerColor = LocalOvenColors.current.groupedRow)
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(PilotLightCopy.SLEEP_ALERT, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(horizontal = 16.dp).semantics { heading() })
            if (away && problem != AlertProblem.Unanswered) {
                // Announced as it appears: TalkBack's focus is on the switch.
                Box(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) { Footer(PilotLightCopy.changeWhileOnline(computer)) }
            }
        }
        blocked()
        when (problem) {
            is AlertProblem.Refused -> SharingError(problem.message)
            AlertProblem.Unanswered -> SharingError(PilotLightCopy.changeWhileOnline(computer))
            null -> {}
        }
        SettingsGroup {
            row { shape ->
                ListItem(
                    headlineContent = { Text(PilotLightCopy.alertSwitch(computer)) },
                    supportingContent = if (shown.byDefault) {
                        { Text(if (shown.on) PilotLightCopy.DEFAULT_ON else PilotLightCopy.DEFAULT_OFF) }
                    } else {
                        null
                    },
                    trailingContent = { Switch(checked = shown.on, onCheckedChange = null, enabled = !away) },
                    colors = rowColors,
                    modifier = Modifier.clip(shape).toggleable(shown.on, enabled = !away, role = Role.Switch) { take(shown.copy(on = it, byDefault = false)) },
                )
            }
        }
        if (shown.on) {
            val quiet = shown.quiet
            SettingsGroup(
                footer = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        shown.utcOffset?.takeIf { quiet != null && it != phoneOffset }?.let { Footer(PilotLightCopy.computersTime(it)) }
                        Footer(PilotLightCopy.quietFooter(computerFirst))
                    }
                },
            ) {
                row { shape ->
                    ListItem(
                        headlineContent = { Text(PilotLightCopy.QUIET_HOURS) },
                        trailingContent = { Switch(checked = quiet != null, onCheckedChange = null, enabled = !away) },
                        colors = rowColors,
                        modifier = Modifier.clip(shape).toggleable(quiet != null, enabled = !away, role = Role.Switch) {
                            take(shown.copy(quiet = if (it) QuietHours.NIGHT else null))
                        },
                    )
                }
                if (quiet != null) {
                    for (from in listOf(true, false)) {
                        row { shape ->
                            ListItem(
                                headlineContent = { Text(if (from) PilotLightCopy.FROM else PilotLightCopy.TO) },
                                trailingContent = { Text(PilotLightCopy.time(if (from) quiet.from else quiet.to, is24Hour), style = MaterialTheme.typography.bodyLarge) },
                                colors = rowColors,
                                modifier = Modifier.clip(shape).clickable(enabled = !away, role = Role.Button) { picking = from },
                            )
                        }
                    }
                }
            }
        }
    }
    val quiet = shown.quiet?.takeIf { shown.on }
    // A window put back while its picker is open, refused say, takes the picker with it.
    LaunchedEffect(quiet == null) { if (quiet == null) picking = null }
    val from = picking
    // Read out here: inside the dialog, the window is the dialog's own.
    val windowHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
    if (quiet != null && from != null) {
        val start = if (from) quiet.from else quiet.to
        val picker = rememberTimePickerState(start.hour, start.minute, is24Hour)
        val time = LocalTime.of(picker.hour, picker.minute)
        val hours = if (from) quiet.copy(from = time) else quiet.copy(to = time)
        TimePickerDialog(
            onDismissRequest = { picking = null },
            title = { Text(if (from) PilotLightCopy.FROM else PilotLightCopy.TO) },
            confirmButton = {
                TextButton(enabled = hours.problem == null, onClick = {
                    picking = null
                    if (hours != quiet) take(shown.copy(quiet = hours))
                }) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = { TextButton(onClick = { picking = null }) { Text(stringResource(R.string.cancel)) } },
        ) {
            // Above the picker, which large text can push past the dialog's end.
            hours.problem?.let { Warning(it, Modifier.padding(bottom = 16.dp).semantics { liveRegion = LiveRegionMode.Polite }) }
            // The dial needs the height: a window under 300 dp tall types the time. A phone on its side
            // keeps the dial, which still leaves OK and Cancel showing at twice the text size.
            if (windowHeight < TimePickerDialogDefaults.MinHeightForTimePicker) TimeInput(picker) else TimePicker(picker)
        }
    }
}

@Composable
private fun Warning(text: String, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(painterResource(R.drawable.ic_error), contentDescription = null, tint = MaterialTheme.colorScheme.error)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}
