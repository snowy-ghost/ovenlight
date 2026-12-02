package com.snowyghost.ovenlight

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.text.format.DateFormat
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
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
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.time.Instant
import java.time.LocalTime
import java.time.Period
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
    /** This phone ever bought on Play: Manage subscription shows though Play no longer returns the purchase, on account hold, and a stopped line asks of no other phone. */
    val boughtOnPlay: Boolean = false,
    val willAutoRenew: Boolean = true,
    /** Play named this account's purchase's order, which a refund request carries: it doesn't for a pending one. */
    val hasOrder: Boolean = false,
    /** The purchases refunds here ended this launch ([PilotLightStore.ended]): a computer refusing one raises no warning. */
    val ended: Set<String> = emptySet(),
    val pending: Boolean = false,
    /** The free month this phone bought isn't over and its purchase still renews ([PilotLightStore.freeMonthRenews]). */
    val freeMonthRenews: Boolean = false,
    /** Play answered this launch's question about the account's purchases, or said it couldn't ([PilotLightStore.restoreAnswers]). */
    val purchasesAnswered: Boolean = true,
    /** This account's subscription is on hold or in a pause: Manage subscription shows, and while nothing else covers, the line that Pilot Light is off for it replaces the plans. */
    val onHold: Boolean = false,
    /** A read this opening started is out: a covering answer, once in, replaces the plans. */
    val looking: Boolean = false,
    /** A hand-off of this purchase was tried for this owner once the computers were read, and ended ([PilotLightStore.looked]). */
    val looked: Boolean = false,
    /** This phone's purchase renews alongside another store's that covers the owner (see [PilotLightStore.twoSubscriptions]). */
    val twoSubscriptions: Boolean = false,
    /** Android blocks Ovenlight's notifications, which Pilot Light's are. */
    val notificationsOff: Boolean = false,
    /** Ovenlight's notification settings in the phone's Settings. */
    val openNotificationSettings: () -> Unit = {},
    /** Android shows the Offline Alert: not blocked with the rest, nor its channel alone. */
    val sleepAlertShows: Boolean = true,
    /** The Offline Alert's channel in the phone's Settings. */
    val openSleepAlertSettings: () -> Unit = {},
    /** Android would pause Ovenlight if left unopened ([UnusedAppPause]). */
    val unusedAppPause: Boolean = false,
    /** Opens Android's page for the pause ([UnusedAppPause.open]). */
    val turnOffPausing: () -> Unit = {},
    val computers: Map<String, PilotLightComputer> = emptyMap(),
    /** The owner's computers as their apps list them, by admin host, answered or not. */
    val owned: Set<String> = emptySet(),
    /** The computers that didn't answer: their Offline Alert shows read-only, since the connector holds it. */
    val away: Set<String> = emptySet(),
    /** Changes a computer's Offline Alert to the settings wanted. */
    val changeAlert: (host: String, wanted: SleepAlert) -> Unit = { _, _ -> },
    /** Offline Alerts as changed here, by host, ahead of the computer's answer. */
    val alertsWanted: Map<String, SleepAlert> = emptyMap(),
    /** The connector's words for a change it refused, by host. */
    val alertProblems: Map<String, AlertProblem> = emptyMap(),
    /** A computer's Offline Alert sheet closed: the connector's words for a change it refused go with it. */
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
    /** Asks Play again on the screen's return, as a restore the app makes on its own: it never raises Android's notification question. */
    val askPlayAgain: () -> Unit = {},
    /** Requests a refund, confirmed ([PilotLightStore.refund]). */
    val refund: () -> Unit = {},
    /** Asks for the screen lock again, with the reason as its title ([MainActivity.confirmOwner]): true to go ahead. */
    val confirm: suspend (reason: String) -> Boolean = { true },
    /** A refund request is out ([PilotLightStore.refunding]). */
    val refunding: Boolean = false,
    /** What the last refund request said, until [refundShown] ([PilotLightStore.refundSaid]). */
    val refundSaid: String? = null,
    /** Another purchase than this phone's covers the owner, so a refund leaves Pilot Light on ([PilotLightStore.coveredBesideThisPhone]). */
    val coveredBesideThisPhone: Boolean = false,
    val manage: () -> Unit = {},
    /** Opens a message to the team in the mail app; the draft when the phone has none. */
    val tellUs: () -> MailDraft? = { null },
    /** As [tellUs], for a refund the relay hands to us ([PilotLightCopy.REFUND_SUPPORT]), with Play's order number. */
    val refundHelp: () -> MailDraft? = { null },
    val privacyPolicy: () -> Unit = {},
    /** Opens [AppLinks.connectorDocs], which the update lines name. */
    val openDocs: () -> Unit = {},
    val problemShown: () -> Unit = {},
    val refundShown: () -> Unit = {},
    /** This phone isn't signed in to the owner's computers ([signedOutOfComputers]). */
    val signedOut: Boolean = false,
    /** Owner mode is off, which [signedOut] then says, rather than on with no account. */
    val ownerModeOff: Boolean = false,
)

/** Settings, Pilot Light: Google Play's plans for it, with terms and restore, under what it does (PilotLightView on iPhone). */
@Composable
fun PilotLightPage(model: AppModel, sheet: MutableState<PilotLightSheet?>, onBack: () -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current as? MainActivity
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
    val unusedAppPause by model.unusedAppPause.collectAsState()
    val turnOffPausing = UnusedAppPause.rememberTurnOff(model)
    val problem by store.problem.collectAsState()
    val refunding by store.refunding.collectAsState()
    val refundSaid by store.refundSaid.collectAsState()
    val looking by store.looking.collectAsState()
    val looked by store.looked.collectAsState()
    val restoreAnswers by store.restoreAnswers.collectAsState()
    val ownerEnabled by model.nodes.ownerEnabled.collectAsState()
    // Read so the page follows a sign-in, as Settings' rows do.
    model.nodes.owner.state.collectAsState().value
    model.nodes.owner.status.collectAsState().value
    LaunchedEffect(Unit) {
        model.pilotLightOpened()
        model.pilotLightOpen()
    }
    val coverage = store.coverage()
    val state = PilotLightScreenState(
        plans = plans, plansProblem = plansProblem, retry = model::pilotLightOpened,
        active = coverage != Coverage.None, boughtHere = coverage == Coverage.Own, boughtOnPlay = store.boughtOnPlayHere,
        willAutoRenew = purchase?.autoRenewing != false, hasOrder = purchase?.order != null, ended = store.ended, pending = pending, freeMonthRenews = store.freeMonthRenews, onHold = onHold, looking = looking, looked = looked, purchasesAnswered = restoreAnswers > 0,
        twoSubscriptions = PilotLightStore.twoSubscriptions(purchase, computers, Instant.now(), machines.map { it.adminHost }.toSet()), computers = computers, owned = machines.map { it.adminHost }.toSet(), away = away, changeAlert = model::changeSleepAlert,
        alertsWanted = alertsWanted, alertProblems = alertProblems, alertSheetClosed = store::alertSheetClosed,
        notificationsOff = !notificationsEnabled, openNotificationSettings = { RuntimePermissions.openNotificationSettings(context) },
        sleepAlertShows = sleepAlertShows, openSleepAlertSettings = { RuntimePermissions.openNotificationSettings(context, PushChannels.COMPUTERS) },
        unusedAppPause = unusedAppPause, turnOffPausing = turnOffPausing,
        appsOn = { host -> machines.firstOrNull { host in it.hosts }?.apps?.map { it.name }.orEmpty() },
        name = { slug, host ->
            machines.firstOrNull { host in it.hosts }?.apps?.firstOrNull { it.slug == slug }?.name
                ?: apps.firstOrNull { !it.isShared && it.slug == slug }?.name ?: slug
        },
        problem = problem,
        buy = store::buy,
        restore = model::pilotLightRestore,
        askPlayAgain = model::pilotLightAskAgain,
        refund = model::pilotLightRefund,
        confirm = { reason -> activity?.confirmOwner(reason) ?: false },
        refunding = refunding,
        refundSaid = refundSaid,
        coveredBesideThisPhone = store.coveredBesideThisPhone,
        manage = { PilotLightStore.openManage(context) },
        tellUs = { MailDraft.contactUs(context, model.nodes).leaving().takeUnless { it.send(context) } },
        refundHelp = { MailDraft.contactUs(context, model.nodes).refund(store.purchase.value?.order).takeUnless { it.send(context) } },
        privacyPolicy = { CustomTabs.open(context, AppLinks.privacyPolicy, model.lifecycle) },
        openDocs = { CustomTabs.open(context, AppLinks.connectorDocs, model.lifecycle) },
        problemShown = store::problemShown,
        refundShown = store::refundShown,
        signedOut = signedOutOfComputers(ownerEnabled, model.nodes.ownerHasNoAccount),
        ownerModeOff = !ownerEnabled,
    )
    PilotLightScreen(state, onBack, sheet)
}

/** Not signed in to the owner's computers, as Settings' Sign out row has it: owner mode off, or on with [hasNoAccount] ([NodeManager.ownerHasNoAccount]). */
internal fun signedOutOfComputers(ownerEnabled: Boolean, hasNoAccount: Boolean) = !ownerEnabled || hasNoAccount

/** Which of Pilot Light's sheets is open: held on the Settings sheet's place, so the lock, which takes the screen apart, keeps it open. */
sealed interface PilotLightSheet {
    /** A computer's offline alert, by its admin host. */
    data class Alert(val host: String) : PilotLightSheet
    data object Missed : PilotLightSheet
    data object HowItWorks : PilotLightSheet
}

@Composable
fun PilotLightScreen(state: PilotLightScreenState, onBack: () -> Unit, sheet: MutableState<PilotLightSheet?> = remember { mutableStateOf(null) }) {
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    var noEmailApp by remember { mutableStateOf<MailDraft?>(null) }
    // Back from Play's page, where a cancel turns renewal off, it asks Play again; opening the screen already did.
    val askPlayAgain by rememberUpdatedState(state.askPlayAgain)
    // Back from fixing Google Play, say: plans it couldn't give are asked for again.
    val plansProblem by rememberUpdatedState(state.plansProblem)
    val retry by rememberUpdatedState(state.retry)
    var shown by remember { mutableStateOf(false) }
    // What Restore subscription found, for this visit: a return from elsewhere restores too, and says nothing.
    var restored by remember { mutableStateOf<String?>(null) }
    var restoring by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        if (shown) {
            askPlayAgain()
            if (plansProblem != null) retry()
        } else {
            shown = true
        }
        onPauseOrDispose {}
    }
    // A subscriber's status and computers come first. A purchase still pending says so in its place.
    val subscribed = state.active && !state.pending
    // On hold or in a pause with nothing else covering: the way to fix it, in place of the pitch and the plans.
    val held = state.onHold && !state.active && !state.pending
    val canManage = state.boughtHere || state.boughtOnPlay || state.onHold
    // Set not to renew: the one way to hear why, with no accounts.
    val asksWhyLeaving = state.boughtHere && !state.willAutoRenew
    val tellUs = { noEmailApp = state.tellUs() }
    // This account's purchase only, once Play named its order: never on hold, nor pending or
    // under the plans, where no subscriber's screen shows.
    val offersRefund = state.boughtHere && state.hasOrder
    var confirmingRefund by remember { mutableStateOf(false) }
    // Play's free month while the first plan, the one chosen at first, offers one and nothing is bought yet: the update lines
    // say when it starts, and How it works how to avoid a charge. The line under the button follows the plan chosen.
    val trial = state.plans?.firstOrNull()?.trial?.takeIf { !subscribed && !held && !state.pending && state.plansProblem == null }
    val restoreTapped = {
        restored = null
        restoring = true
        state.restore {
            restored = it
            restoring = false
        }
    }
    val buy = { plan: PilotLightPlan -> state.buy(plan, activity) }
    val open = { it: PilotLightSheet -> sheet.value = it }
    // Anyone without Pilot Light has the offer pinned under what it does, and a subscriber nothing to buy.
    val offer: (@Composable ColumnScope.() -> Unit)? = if (subscribed || held) null else {
        { Offer(state, held = false, canManage, asksWhyLeaving, tellUs, restored, restoring, buy, restoreTapped, Modifier.padding(start = 24.dp, top = 12.dp, end = 24.dp)) }
    }
    GroupedScreen(PilotLightCopy.CHANNEL, onBack = onBack, scroll = rememberScrollState(), bottomBar = offer, pinnedEdge = true) {
        when {
            subscribed -> Subscribed(state, open, canManage, asksWhyLeaving, tellUs, askRefund = { confirmingRefund = true }.takeIf { offersRefund }, state.refunding)
            held -> Column(verticalArrangement = Arrangement.spacedBy(32.dp)) {
                Offer(state, held = true, canManage, asksWhyLeaving, tellUs, restored, restoring, buy, restoreTapped, free.padding(top = 16.dp))
                SettingsGroup { missedAndHow(PilotLightCopy.missedFact(countedApps(state), subscriber = false), nothingMissed = false, open) }
            }
            else -> Pitch(state, trial, open)
        }
    }
    // A subscriber hears how to avoid a charge only while the free month this phone bought still renews, not merely while Play shows a trial.
    Sheets(state, sheet, freeMonth = trial != null || subscribed && state.freeMonthRenews, subscribed)
    noEmailApp?.let { NoEmailAppDialog(it, onDismiss = { noEmailApp = null }) }
    state.problem?.let { problem ->
        AlertDialog(
            onDismissRequest = state.problemShown,
            title = { Text(PilotLightCopy.COULDNT_SUBSCRIBE) },
            text = { DialogText(problem) },
            confirmButton = { TextButton(onClick = state.problemShown) { Text(stringResource(R.string.ok)) } },
        )
    }
    // No system sheet comes first, and a refund ends the subscription at once. Keep subscription leaves everything as it was.
    if (confirmingRefund) {
        AlertDialog(
            onDismissRequest = { confirmingRefund = false },
            title = { Text(PilotLightCopy.REFUND_TITLE) },
            text = {
                DialogText(
                    if (state.coveredBesideThisPhone) PilotLightCopy.REFUND_CONFIRM_BESIDE
                    else "${PilotLightCopy.REFUND_CONFIRM} ${PilotLightCopy.REFUND_NOTHING} ${PilotLightCopy.REFUND_AGAIN}",
                )
            },
            confirmButton = {
                // The screen lock again first, as for the other owner actions: a refund ends what the
                // owner paid for. A canceled prompt changes nothing.
                TextButton(onClick = {
                    confirmingRefund = false
                    scope.launch { if (state.confirm(PilotLightCopy.REFUND)) state.refund() }
                }) { Text(PilotLightCopy.REFUND_YES) }
            },
            dismissButton = { TextButton(onClick = { confirmingRefund = false }) { Text(PilotLightCopy.REFUND_KEEP) } },
        )
    }
    // What a request said, in a dialog as the question was: over the plans too, once a refund shows them.
    state.refundSaid?.let { said ->
        // One the relay hands to us has Contact us, with Play's order number.
        val needsUs = said == PilotLightCopy.REFUND_SUPPORT
        val ok = @Composable { TextButton(onClick = state.refundShown) { Text(stringResource(R.string.ok)) } }
        AlertDialog(
            onDismissRequest = state.refundShown,
            text = { DialogText(said) },
            confirmButton = if (!needsUs) ok else {
                {
                    TextButton(onClick = {
                        state.refundShown()
                        noEmailApp = state.refundHelp()
                    }) { Text(stringResource(R.string.contact_us)) }
                }
            },
            dismissButton = ok.takeIf { needsUs },
        )
    }
}

/** Free content's 24 margin, inside [GroupedScreen]'s 16, which grouped rows keep. */
private val free = Modifier.padding(horizontal = 8.dp)

/**
 * A subscriber's screen, a grouped list as Settings is: that Pilot Light is on, under its flame,
 * or only that they're subscribed, under it unlit, until some computer has it; when it starts, if
 * no computer has it yet; notifications turned off, with the way to turn
 * them on; Manage subscription, where Play shows the plan and its date, and what goes with it;
 * each computer's offline alert, with what it warns of; then what was missed and how it works.
 */
@Composable
private fun Subscribed(
    state: PilotLightScreenState, open: (PilotLightSheet) -> Unit, canManage: Boolean, asksWhyLeaving: Boolean, tellUs: () -> Unit,
    askRefund: (() -> Unit)?, refunding: Boolean,
) {
    val is24Hour = DateFormat.is24HourFormat(LocalContext.current)
    val primary = MaterialTheme.colorScheme.primary
    val manages = canManage || askRefund != null || asksWhyLeaving
    Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
        // On once some computer has taken the purchase, or is remembered on from an earlier launch: never back to subscribed after a read.
        val on = state.computers.values.any { PilotLightStore.isOn(it) }
        // Each computer's warning, in its place below, or under the header when no computer can use Pilot Light yet.
        val warnings = computerWarnings(state)
        val waiting = allTooOld(state)
        // Asleep, out of reach or none known at the look: only once it's over, so a purchase a
        // computer takes at once never shows it. Never beside a refusal, whose line says what happened.
        val coming = !state.signedOut && !waiting && !on && state.looked && state.computers.values.none { (it as? PilotLightComputer.Status)?.status?.refused == true }
        // Eased in as the page's other late lines are, unless it was there when the page opened.
        val comingAtOpen = remember { coming }
        // An offline alert that comes as the line goes (the computer took the purchase) takes its
        // place in the same frame, so the rows below move once.
        val hadComing = remember { booleanArrayOf(coming) }
        val comingWent = hadComing[0] && !coming
        SideEffect { hadComing[0] = coming }
        Column {
            Column(free) {
                // From subscribed to on, the flame lights and the title crossfades rather than snapping,
                // and TalkBack says the new title.
                // Unlit it's the mid tone, as iPhone's secondary grey: a solid glyph in the line's colour reads near-black.
                val flame by animateColorAsState(if (on) primary else MaterialTheme.colorScheme.outline, tween(300), label = "flame")
                Icon(painterResource(R.drawable.ic_local_fire_department), contentDescription = null, tint = flame, modifier = Modifier.size(32.dp))
                Spacer(Modifier.height(8.dp))
                // Play's purchase never says which base plan it's on, so no plan line follows.
                Crossfade(on, animationSpec = tween(300), label = "title") { lit ->
                    Text(
                        if (lit) PilotLightCopy.ON else PilotLightCopy.SUBSCRIBED, style = OvenType.displayTitle,
                        modifier = Modifier.semantics {
                            heading()
                            liveRegion = LiveRegionMode.Polite
                        },
                    )
                }
                // Held here, the held purchase is the one to manage, in Google Play: not the store that covers.
                val lines = listOfNotNull(
                    PilotLightCopy.ON_HOLD_COVERED.takeIf { state.onHold },
                    PilotLightCopy.MANAGED_ELSEWHERE.takeIf { managedElsewhere(state) && !state.onHold },
                )
                for (line in lines) Small(line, Modifier.padding(top = 8.dp))
            }
            // Signed out, nothing reaches the computers, so the slot says that instead.
            if (state.signedOut) Box(Modifier.padding(top = 24.dp)) { Footer(if (state.ownerModeOff) PilotLightCopy.SIGNED_OUT_OWNER_OFF else PilotLightCopy.SIGNED_OUT_NO_ACCOUNT) }
            if (coming) Arriving(comingAtOpen, top = 24.dp) { Footer(PilotLightCopy.startsOnceReached(ownsOne(state))) }
        }
        if (waiting && !state.signedOut) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                for ((_, line) in warnings) Linked(line, state.openDocs, Modifier.padding(horizontal = 16.dp))
            }
        }
        // The offline alerts' channel only while some computer's alert is on, or may be: one not heard from this launch, remembered from an earlier one. One turned off, or too old to have one, is the person's choice.
        val alertOn = state.computers.values.any { (it as? PilotLightComputer.Status)?.status?.let { status -> status.sleepAlert?.on ?: (status.answered == null) } == true }
        val fix = blocked(state, alertOn)
        if (fix != null) {
            SettingsGroup(footer = { Footer(fix.first) }) {
                row { shape -> SettingsRow(shape, stringResource(R.string.open_settings), color = primary, onClick = fix.second) }
            }
        } else {
            // In the same place once nothing blocks them.
            UnusedAppPause.line(state.unusedAppPause, pilotLightOn = true, notificationsOff = state.notificationsOff, appNotificationsShow = false)?.let { UnusedAppPauseGroup(it.text(), state.turnOffPausing) }
        }
        if (manages) {
            SettingsGroup(footer = if (state.twoSubscriptions) { { Footer(PilotLightCopy.TWO_SUBSCRIPTIONS) } } else null) {
                if (canManage) row { shape -> SettingsRow(shape, PilotLightCopy.MANAGE, supporting = PilotLightCopy.MANAGE_DETAIL.takeUnless { state.onHold }, color = primary, onClick = state.manage) }
                // Right under Manage subscription, with no scroll before it; dimmed while a request is out.
                askRefund?.let { ask ->
                    row { shape ->
                        SettingsRow(
                            shape, PilotLightCopy.REFUND, color = if (refunding) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f) else primary,
                            enabled = !refunding, onClick = ask,
                        )
                    }
                }
                if (asksWhyLeaving) row { shape -> SettingsRow(shape, PilotLightCopy.TELL_US, color = primary, onClick = tellUs) }
            }
        }
        // Each computer's offline alert, which opens its sheet, under its name when there's more
        // than one, with what it warns of; one with a warning and no alert, or one the relay
        // refused, which it won't watch, says it in the same place.
        // One that arrives while the page is open moves in as the plans page's lines do, unless it takes the line's place under the title.
        val hosts = state.computers.keys.sorted()
        val alerting = hosts.filter { (state.computers[it] as? PilotLightComputer.Status)?.status?.let { it.sleepAlert != null && !it.refused } == true }
        val blocks = hosts.mapNotNull { host ->
            val status = (state.computers[host] as? PilotLightComputer.Status)?.status
            val alert = status?.sleepAlert
            val warning = warnings[host]
            if (status == null || alert == null || status.refused) {
                warning?.takeUnless { waiting }?.let { "warning $host" to @Composable { Linked(it, state.openDocs, Modifier.padding(horizontal = 16.dp)) } }
            } else {
                "alert $host" to @Composable {
                    SettingsGroup(header = PilotLightCopy.computerFirst(status.computer, state.appsOn(host)).takeIf { alerting.size > 1 }, footer = warning?.let { { Linked(it, state.openDocs, Modifier.padding(horizontal = 16.dp)) } }) {
                        row { shape ->
                            SettingsRow(
                                shape, PilotLightCopy.SLEEP_ALERT, supporting = PilotLightCopy.sleepAlert(alert, is24Hour, watched = status.watched, shows = state.sleepAlertShows, reachable = host !in state.away),
                                icon = R.drawable.ic_notifications, onClick = { open(PilotLightSheet.Alert(host)) },
                            )
                        }
                    }
                }
            }
        }
        val atOpen = remember { blocks.map { it.first }.toSet() }
        if (blocks.isNotEmpty()) {
            Column {
                blocks.forEachIndexed { index, (id, block) ->
                    key(id) { Arriving(id in atOpen || comingWent, top = if (index == 0) 0.dp else 24.dp, block) }
                }
            }
        }
        // Nothing until some computer has answered.
        SettingsGroup { missedAndHow(PilotLightCopy.missedFact(countedApps(state), subscriber = true), nothingMissed = state.computers.values.any { it is PilotLightComputer.Status }, open) }
    }
}

/**
 * The offer's scroll, over the pinned [Offer]: the headline, what holds Pilot Light back on a
 * computer and what it does, then whether the computers are still being read, who pays, what the
 * computers missed, how it works, the lines for computers that need an update (with when Play's
 * free month, [trial], starts), and the small print.
 */
@Composable
private fun Pitch(state: PilotLightScreenState, trial: String?, open: (PilotLightSheet) -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    // What holds Pilot Light back on a computer, before what it does: the computers that refused the
    // purchase, each by its first sentence, with why and what to do said once after the last of those
    // refused for the same reason, then any other warning. Those too old for it say so at the end,
    // under How it works.
    val warnings = computerWarnings(state)
    fun status(host: String) = (state.computers[host] as? PilotLightComputer.Status)?.status
    val (stopped, rest) = warnings.keys.sorted().partition { status(it)?.refused == true }
    val others = rest.filter { state.computers[it] !is PilotLightComputer.TooOld }
    val lines = buildList<Pair<String, @Composable () -> Unit>> {
        if (stopped.isNotEmpty()) {
            val line = listOf(null, PilotLightStatus.RefusedFor.TooManyConnectors, PilotLightStatus.RefusedFor.Closed).flatMap { reason ->
                val group = stopped.filter { status(it)?.refusedFor == reason }
                group.map { PilotLightCopy.stopped(state.appsOn(it), ownsOne(state)) } +
                    listOfNotNull(PilotLightCopy.stoppedRest(reason, many = group.size > 1, boughtHere = state.boughtOnPlay).takeIf { group.isNotEmpty() })
            }.joinToString(" ")
            add("stopped" to { Text(line, style = MaterialTheme.typography.bodyMedium) })
        }
        for (host in others) add("warning $host" to { Warning(warnings.getValue(host)) })
    }
    val updates = updateLines(state, freeMonth = trial != null).map { (kind, line) -> "update $kind" to line }
    val atOpen = remember { (lines.map { it.first } + updates.map { it.first }).toSet() }
    Column(free) {
        Text(PilotLightCopy.HEADLINE, style = OvenType.displayTitle, modifier = Modifier.semantics { heading() })
        lines.forEachIndexed { index, (id, line) ->
            key(id) { Arriving(id in atOpen, top = if (index == 0) 16.dp else 12.dp, line) }
        }
        Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PilotLightCopy.pitch.zip(pitchIcons) { (title, detail), icon ->
                Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Icon(painterResource(icon), contentDescription = null, tint = primary, modifier = Modifier.size(24.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(title, style = MaterialTheme.typography.titleSmall)
                        Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        // Where it moves nothing above it as it comes and goes, as iPhone's looking label.
        val looking = remember { MutableTransitionState(state.looking && !state.pending) }.apply { targetState = state.looking && !state.pending }
        AnimatedVisibility(looking, enter = expandVertically(tween(300)) + fadeIn(tween(200, delayMillis = 300)), exit = fadeOut(tween(150)) + shrinkVertically(tween(300, delayMillis = 150))) {
            Small(ConnectionCopy.lookingFor(owner = null), Modifier.padding(top = 20.dp))
        }
        Text(PilotLightCopy.YOU_PAY, Modifier.padding(top = 20.dp), style = MaterialTheme.typography.bodyMedium)
    }
    Spacer(Modifier.height(24.dp))
    SettingsGroup { missedAndHow(PilotLightCopy.missedFact(countedApps(state), subscriber = false), nothingMissed = false, open) }
    Column(free) {
        updates.forEachIndexed { index, (id, line) ->
            key(id) { Arriving(id in atOpen, top = if (index == 0) 24.dp else 12.dp) { Linked(line, state.openDocs, style = MaterialTheme.typography.bodyMedium, color = Color.Unspecified) } }
        }
    }
    Spacer(Modifier.height(24.dp))
    SmallPrint(state)
}

/**
 * The Missed this week row, opening its sheet with the week's [fact], or reading
 * [PilotLightCopy.NOTHING_MISSED] with no tap when [nothingMissed]; then How it works.
 */
private fun GroupRows.missedAndHow(fact: String?, nothingMissed: Boolean, open: (PilotLightSheet) -> Unit) {
    if (fact != null) {
        row { shape -> SettingsRow(shape, PilotLightCopy.MISSED, supporting = fact, onClick = { open(PilotLightSheet.Missed) }) }
    } else if (nothingMissed) {
        row { shape -> SettingsRow(shape, PilotLightCopy.MISSED, supporting = PilotLightCopy.NOTHING_MISSED) }
    }
    row { shape -> SettingsRow(shape, PilotLightCopy.HOW_IT_WORKS, onClick = { open(PilotLightSheet.HowItWorks) }) }
}

/** Each app's counts on the owner's computers, by its name, in the computers' order. */
private fun countedApps(state: PilotLightScreenState) = state.computers.keys.sorted().flatMap { countedOn(state, it) }

private fun countedOn(state: PilotLightScreenState, host: String) =
    (state.computers[host] as? PilotLightComputer.Status)?.status?.apps.orEmpty().map { state.name(it.slug, host) to it }

/**
 * Whether the owner has one computer, which the page then calls "your computer": as their apps
 * list them, or until that listing is read, as Pilot Light read them. A remembered answer no
 * listing names counts only for coverage, so it's no computer here.
 */
private fun ownsOne(state: PilotLightScreenState) = state.owned.ifEmpty { state.computers.keys }.size == 1

/**
 * Pilot Light is on through another store's purchase, which Google Play can't change or cancel.
 * Not before Play first answers, since the purchase a computer holds may be this phone's.
 */
private fun managedElsewhere(state: PilotLightScreenState) = state.active && !state.boughtHere && state.purchasesAnswered

/** The plans page's lines for the computers too old for Pilot Light, naming no apps, saying when a [freeMonth] Play offers starts. */
private fun updateLines(state: PilotLightScreenState, freeMonth: Boolean): List<Pair<String, String>> {
    val kinds = state.computers.values.filterIsInstance<PilotLightComputer.TooOld>().groupingBy { it.updatesItself }.eachCount()
    val only = ownsOne(state)
    val all = state.owned.ifEmpty { state.computers.keys }.size
    val count = kinds.values.sum()
    if (kinds.size == 2) return listOf("both" to PilotLightCopy.updateLineBothKinds(count, all = count == all, freeMonth))
    return kinds.map { (updatesItself, n) -> "$updatesItself" to PilotLightCopy.updateLine(updatesItself, n, only, all = n == all, freeMonth) }
}

/**
 * A line on the plans page, under its headline or above its small print. One there when the page
 * opened shows at once. One that arrives later first makes its room, sliding what follows down,
 * then fades in, so its words never draw over what they push, as on iPhone. [top] is its space
 * above, eased when a line arrives above it.
 */
@Composable
private fun Arriving(atOpen: Boolean, top: Dp, content: @Composable () -> Unit) {
    val shown = remember { MutableTransitionState(atOpen) }.apply { targetState = true }
    val space by animateDpAsState(top, tween(300), label = "space")
    AnimatedVisibility(shown, enter = expandVertically(tween(300)) + fadeIn(tween(200, delayMillis = 300))) {
        // TalkBack says one that arrives, as it does the other lines that change on this screen.
        Box(Modifier.padding(top = space).then(if (atOpen) Modifier else Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite })) { content() }
    }
}

/** Every one of the owner's computers is too old for Pilot Light, so the subscriber's page says so under its header. */
private fun allTooOld(state: PilotLightScreenState) =
    state.owned.ifEmpty { state.computers.keys }.let { owned -> owned.isNotEmpty() && owned.all { state.computers[it] is PilotLightComputer.TooOld } }

/** By what Pilot Light does: what it encrypts, and how many computers and phones it covers. */
@Composable
private fun SmallPrint(state: PilotLightScreenState) {
    Column(free, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Small(PilotLightCopy.FOOTNOTE)
        // Beside a computer's warning that it reached the phone line, which says the same, without the phones.
        val warnsOfPhones = state.computers.values.any { it is PilotLightComputer.Status && PilotLightCopy.warnsOfPhoneLimit(it.status, Instant.now()) }
        Small(if (warnsOfPhones) PilotLightCopy.COVERS else PilotLightCopy.PHONES)
    }
}

/**
 * The offer, pinned: Play's plans, the first chosen, with Try it free and the line that it
 * renews, with a free month's dates, and what a cancel and a refund leave, or while they can't show, why, with its spinner or Try again; then Restore subscription
 * and the privacy policy, and what a restore they tapped found, with a spinner in its button
 * while Play is asked. [held]: in the scroll instead, the line that the subscription is on hold
 * over Manage subscription, filled, in place of the plans.
 */
@Composable
private fun Offer(
    state: PilotLightScreenState, held: Boolean, canManage: Boolean, asksWhyLeaving: Boolean, tellUs: () -> Unit, restored: String?, restoring: Boolean,
    buy: (PilotLightPlan) -> Unit, restore: () -> Unit, modifier: Modifier,
) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        val center = Modifier.fillMaxWidth()
        when {
            // Said as it shows: it comes once Play answers the purchase, away from where the person tapped.
            state.pending -> Small(PilotLightCopy.PENDING, center.semantics { liveRegion = LiveRegionMode.Polite }, TextAlign.Center)
            held -> {
                // Off only once the computers have answered: another purchase may still cover.
                if (state.looking) {
                    Small(ConnectionCopy.lookingFor(owner = null), center, TextAlign.Center)
                } else {
                    Text(PilotLightCopy.ON_HOLD, center, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                }
                Button(onClick = state.manage, modifier = Modifier.padding(top = 16.dp).then(planWidth).heightIn(min = 56.dp)) {
                    Text(PilotLightCopy.MANAGE, style = MaterialTheme.typography.titleMedium)
                }
            }
            state.plansProblem == BillingProblem.Unavailable -> Small(PilotLightCopy.UNAVAILABLE, center, TextAlign.Center)
            state.plansProblem == BillingProblem.NotSold -> Small(PilotLightCopy.NOT_SOLD, center, TextAlign.Center)
            state.plansProblem != null -> {
                val problem = if (state.plansProblem == BillingProblem.Offline) BillingProblem.Offline.message else PilotLightCopy.PLANS_FAILED
                // Said once: a restore that found the same says it below, as TalkBack hears it.
                // Said as it shows, so Try again's answer is heard.
                if (restored != problem) Small(problem, center.semantics { liveRegion = LiveRegionMode.Polite }, TextAlign.Center)
                TextButton(onClick = state.retry) { Text(stringResource(R.string.try_again)) }
            }
            state.plans == null -> CircularProgressIndicator()
            else -> Plans(state.plans, buy)
        }
        FlowRow(Modifier.padding(top = if (held) 8.dp else 4.dp), horizontalArrangement = Arrangement.Center) {
            if (canManage && !held) TextButton(onClick = state.manage) { Text(PilotLightCopy.MANAGE) }
            if (asksWhyLeaving) TextButton(onClick = tellUs) { Text(PilotLightCopy.TELL_US) }
            TextButton(onClick = restore, enabled = !restoring) {
                if (restoring) {
                    CircularProgressIndicator(Modifier.size(18.dp).clearAndSetSemantics {}, color = LocalContentColor.current, strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                Text(PilotLightCopy.RESTORE)
            }
            TextButton(onClick = state.privacyPolicy) { Text(stringResource(R.string.settings_privacy_policy)) }
        }
        restored?.let { Small(it, center.semantics { liveRegion = LiveRegionMode.Polite }, TextAlign.Center) }
    }
}

/** Small print, as the screen's footnotes and status lines have it. */
@Composable
private fun Small(text: String, modifier: Modifier = Modifier, textAlign: TextAlign? = null) =
    Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = textAlign)

/** [text] in [Footer]'s type, unless [style] says otherwise, with its [PilotLightCopy.DOCS] a link that [open]s it as the page's other links open. */
@Composable
private fun Linked(text: String, open: () -> Unit, modifier: Modifier = Modifier, style: TextStyle = MaterialTheme.typography.bodySmall, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    val primary = MaterialTheme.colorScheme.primary
    val at = text.indexOf(PilotLightCopy.DOCS)
    val annotated = buildAnnotatedString {
        if (at < 0) {
            append(text)
        } else {
            append(text.substring(0, at))
            // Whole on one line: a word joiner after each slash, where a line could otherwise break.
            withLink(LinkAnnotation.Url(AppLinks.connectorDocs.toString(), TextLinkStyles(SpanStyle(color = primary, textDecoration = TextDecoration.Underline))) { open() }) {
                append(PilotLightCopy.DOCS.replace("/", "/\u2060"))
            }
            append(text.substring(at + PilotLightCopy.DOCS.length))
        }
    }
    Text(annotated, modifier, style = style, color = color)
}

/** Beside [PilotLightCopy.pitch]'s rows, in order. */
private val pitchIcons = listOf(R.drawable.ic_history, R.drawable.ic_person_add, R.drawable.ic_notifications, R.drawable.ic_computer)

/** The plans' and their button's width, and Manage subscription's in their place. */
private val planWidth = Modifier.widthIn(max = 440.dp).fillMaxWidth()

/** Play's plans as two selectable rows, the first chosen, with what each costs, then Try it free (or Subscribe), the line that it renews, and what a cancel and a refund leave. */
@Composable
private fun Plans(plans: List<PilotLightPlan>, buy: (PilotLightPlan) -> Unit) {
    var chosen by remember(plans) { mutableStateOf(plans.firstOrNull()) }
    // A step off the pinned bar in both looks: dark's grouped rows are the tinted bar's own tone.
    val row = if (isSystemInDarkTheme()) MaterialTheme.colorScheme.surfaceContainerHighest else LocalOvenColors.current.groupedRow
    Column(planWidth.selectableGroup(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        plans.forEachIndexed { index, plan ->
            val shape = segmentShape(index, plans.size, MaterialTheme.shapes.large, MaterialTheme.shapes.extraSmall)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(shape).background(row)
                    .selectable(selected = plan == chosen, role = Role.RadioButton) { chosen = plan }.padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = plan == chosen, onClick = null)
                Column {
                    Text(PilotLightCopy.plan(plan.basePlan), style = MaterialTheme.typography.titleSmall)
                    Text(PilotLightCopy.terms(plan), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    chosen?.let { plan ->
        Button(onClick = { buy(plan) }, modifier = Modifier.padding(top = 12.dp).then(planWidth).heightIn(min = 56.dp)) {
            Text(if (plan.trial != null) PilotLightCopy.TRY_FREE else PilotLightCopy.SUBSCRIBE, style = MaterialTheme.typography.titleMedium)
        }
    }
    // Play's terms want it by the offer, never past the fold, and with a free month its dates too:
    // pinned with the button, they show wherever the button does, the sentence that states the
    // renewal in bold, then what a cancel and a refund leave.
    val (renews, line) = chosen?.trial?.let { period ->
        val (ends, cancelBy) = PilotLightCopy.freeMonthDates(ZonedDateTime.now(), Period.parse(period))
        PilotLightCopy.freeMonthRenews(ends.toLocalDate()) to PilotLightCopy.freeMonth(ends.toLocalDate(), cancelBy)
    } ?: (PilotLightCopy.RENEWS to PilotLightCopy.RENEWS)
    val bold = buildAnnotatedString {
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(renews) }
        append(line.removePrefix(renews))
    }
    val center = Modifier.fillMaxWidth()
    Text(bold, center.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    Small(PilotLightCopy.REFUND_TERMS, center.padding(top = 4.dp), TextAlign.Center)
}

/**
 * Each computer's warning, by its host in order: when Pilot Light starts on one too old for it, or what the relay
 * holds back from it (see [PilotLightCopy.warning]), by its apps, or for the owner's only
 * computer, as "your computer".
 */
@Composable
private fun computerWarnings(state: PilotLightScreenState): Map<String, String> {
    val is24Hour = DateFormat.is24HourFormat(LocalContext.current)
    val only = ownsOne(state)
    return state.computers.keys.sorted().mapNotNull { host ->
        when (val computer = state.computers[host]) {
            is PilotLightComputer.TooOld -> PilotLightCopy.updateDetail(computer.updatesItself, state.appsOn(host), only)
            // The owner ended that purchase themself a moment ago, by a refund here.
            is PilotLightComputer.Status -> computer.status.takeUnless { it.refused && it.proof != null && it.proof in state.ended }
                ?.let { PilotLightCopy.warning(it, state.appsOn(host), only, Instant.now(), state.phoneOffset, is24Hour) }
            null -> null
        }?.let { host to it }
    }.toMap()
}

/**
 * The sheet open over Pilot Light ([PilotLightSheet]), composed whether Pilot Light is on or off.
 * A computer's offline alert shows only while Pilot Light is on and the computer has it and
 * isn't refused, as its row does, so one that closed for losing any of those stays closed when it
 * comes back.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Sheets(state: PilotLightScreenState, sheet: MutableState<PilotLightSheet?>, freeMonth: Boolean, subscribed: Boolean) {
    val is24Hour = DateFormat.is24HourFormat(LocalContext.current)
    var open by sheet
    val alertFor = (open as? PilotLightSheet.Alert)?.host
    val alertShown = alertFor?.takeIf { state.active && (state.computers[it] as? PilotLightComputer.Status)?.status?.let { it.sleepAlert != null && !it.refused } == true }
    LaunchedEffect(alertFor, alertShown) { if (alertFor != null && alertShown == null) open = null }
    // However it closes, the screen leaving included.
    alertShown?.let { host -> DisposableEffect(host) { onDispose { state.alertSheetClosed(host) } } }
    val shown = open?.takeIf { it !is PilotLightSheet.Alert || alertShown != null } ?: return
    ModalBottomSheet(onDismissRequest = { open = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), dragHandle = { SheetDragHandle() }) {
        when (shown) {
            is PilotLightSheet.Alert -> {
                val host = shown.host
                val status = (state.computers[host] as? PilotLightComputer.Status)?.status ?: return@ModalBottomSheet
                val alert = status.sleepAlert ?: return@ModalBottomSheet
                SleepAlertSheet(
                    PilotLightCopy.computer(status.computer, state.appsOn(host)), PilotLightCopy.computerFirst(status.computer, state.appsOn(host)),
                    state.alertsWanted[host] ?: alert, state.alertProblems[host], away = host in state.away, phoneOffset = state.phoneOffset, is24Hour = is24Hour,
                    blocked = { NotificationsBlocked(state, alertOn = (state.alertsWanted[host] ?: alert).on) },
                    take = { state.changeAlert(host, it) },
                )
            }
            PilotLightSheet.Missed -> MissedSheet(state, subscribed)
            PilotLightSheet.HowItWorks -> HowItWorksSheet(freeMonth, cancelInPlay = state.purchasesAnswered && !managedElsewhere(state), state.privacyPolicy)
        }
    }
}

/**
 * Missed this week: what it counts, what each app missed (an app that missed nothing has no
 * lines), under its computer's name when more than one computer missed something, and who keeps the counts.
 */
@Composable
private fun MissedSheet(state: PilotLightScreenState, subscribed: Boolean) {
    val byComputer = state.computers.keys.sorted().map { host ->
        host to countedOn(state, host).map { (name, counts) -> name to PilotLightCopy.counts(counts, subscribed) }.filter { it.second.isNotEmpty() }
    }.filter { it.second.isNotEmpty() }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(PilotLightCopy.MISSED, style = OvenType.displayTitle, modifier = Modifier.semantics { heading() })
        Text(PilotLightCopy.MISSED_OPENING, style = MaterialTheme.typography.bodyMedium)
        if (byComputer.isEmpty()) Text(PilotLightCopy.NOTHING_MISSED, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        for ((host, rows) in byComputer) {
            if (byComputer.size > 1) {
                val named = (state.computers[host] as? PilotLightComputer.Status)?.status?.computer
                Text(PilotLightCopy.computerFirst(named, state.appsOn(host)), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp).semantics { heading() })
            }
            for ((name, lines) in rows) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(name, style = MaterialTheme.typography.titleSmall)
                    for (line in lines) Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Small(PilotLightCopy.missedClosing(many = !ownsOne(state)))
    }
}

/**
 * How it works: its questions and answers, with the line for the owner's agent shown in full
 * over the button that copies it, then the open source line and the privacy policy.
 */
@Composable
private fun HowItWorksSheet(freeMonth: Boolean, cancelInPlay: Boolean, privacyPolicy: () -> Unit) {
    val context = LocalContext.current
    Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Text(PilotLightCopy.HOW_IT_WORKS, style = OvenType.displayTitle, modifier = Modifier.semantics { heading() })
        for ((question, answer) in PilotLightCopy.howItWorks(freeMonth, cancelInPlay)) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(question, style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
                Text(answer, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (question == PilotLightCopy.HOW_NOTIFY) {
                    var copied by remember { mutableStateOf(false) }
                    // Back to Copy a line, so a second copy is announced again.
                    LaunchedEffect(copied) { if (copied) { delay(2.seconds); copied = false } }
                    Text(
                        PilotLightCopy.AGENT_LINE, style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 8.dp).fillMaxWidth().clip(MaterialTheme.shapes.medium).background(LocalOvenColors.current.groupedRow).padding(16.dp),
                    )
                    // Tonal, since an outline in the dark scheme stays under 3:1 against the page.
                    FilledTonalButton(
                        onClick = {
                            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(PilotLightCopy.COPY_LINE, PilotLightCopy.AGENT_LINE))
                            copied = true
                        },
                        modifier = Modifier.padding(top = 8.dp),
                    ) {
                        Icon(painterResource(if (copied) R.drawable.ic_check else R.drawable.ic_content_copy), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        // Announced as it turns to Copied (not as it turns back), which Android 12 and earlier don't confirm.
                        Text(if (copied) PilotLightCopy.COPIED else PilotLightCopy.COPY_LINE, Modifier.semantics { if (copied) liveRegion = LiveRegionMode.Polite })
                    }
                }
            }
        }
        Column {
            Small(PilotLightCopy.OPEN_SOURCE)
            // Its words line up with the sheet's text.
            TextButton(onClick = privacyPolicy, modifier = Modifier.padding(top = 8.dp).offset(x = (-12).dp)) { Text(stringResource(R.string.settings_privacy_policy)) }
        }
    }
}

/**
 * Notifications off for Ovenlight in Android's settings, or the offline alerts' channel while
 * [alertOn], with the way to turn them on, in a computer's offline alert sheet.
 */
@Composable
private fun NotificationsBlocked(state: PilotLightScreenState, alertOn: Boolean) {
    val (warning, open) = blocked(state, alertOn) ?: return
    // The button's words line up with the warning's edge.
    Column {
        Warning(warning, Modifier.padding(horizontal = 16.dp))
        TextButton(onClick = open, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) { Text(stringResource(R.string.open_settings)) }
    }
}

/** What [NotificationsBlocked] says, and the settings its button opens, or null when nothing is blocked. */
private fun blocked(state: PilotLightScreenState, alertOn: Boolean): Pair<String, () -> Unit>? = when {
    state.notificationsOff -> PilotLightCopy.NOTIFICATIONS_OFF to state.openNotificationSettings
    !state.sleepAlertShows && alertOn -> PilotLightCopy.SLEEP_ALERT_BLOCKED to state.openSleepAlertSettings
    else -> null
}

/**
 * A computer's Offline Alert: the switch, with why it's on or off while the owner never set it,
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
            Text(PilotLightCopy.SLEEP_ALERT, style = OvenType.displayTitle, modifier = Modifier.padding(horizontal = 16.dp).semantics { heading() })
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
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Icon(painterResource(R.drawable.ic_error), contentDescription = null, tint = MaterialTheme.colorScheme.error)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}
