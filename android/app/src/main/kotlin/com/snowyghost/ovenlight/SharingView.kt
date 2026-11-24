package com.snowyghost.ovenlight

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.PersistableBundle
import android.text.format.DateFormat
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.WriterException
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The words for group invites and moving a device, as the iPhone's, with Android's sentence case. */
object SharingCopy {
    const val inviteGroup = "Invite a group"
    const val groupName = "Group name"
    const val groupNamePrompt = "Family chat"
    const val groupFooter =
        "One link for up to 10 phones, for 3 days. Each person types their name as they join. Anyone with the link can join, so share it only in a chat you trust."
    fun groupPlaces(places: Long) = "For up to $places phones."
    fun groupResult(appName: String) =
        "Anyone with the link can join without your approval and reaches only $appName. Share it only in a chat you trust."

    /** An open invite's row: whom it's for, then what it is and when it expires, or why the connector canceled a group link. */
    fun inviteTitle(invite: AdminInvite) = if (invite.group) invite.to else "For ${invite.to}"
    fun inviteDetail(invite: AdminInvite, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
        invite.canceledWhy?.let { return "Canceled: $it." }
        val kind = when {
            invite.group -> "Group, ${invite.joined} of ${invite.places} joined"
            invite.review == true -> "Review invite"
            else -> "Unused"
        }
        return "$kind, ${if (invite.expires.isAfter(now)) "expires" else "expired"} ${invite.expiresIn(now, zone)}"
    }

    /**
     * Whether a removal of these guest records leaves copies on their phones: one of their
     * apps keeps copies for everyone.
     */
    fun keepsCopies(guests: List<AdminGuest>, apps: List<AdminApp>): Boolean {
        val slugs = guests.map { it.app }.toSet()
        return apps.any { it.guestsKeepCopies && it.slug in slugs }
    }

    /**
     * What removing someone from one app says (their name, then the app's), which with guests'
     * copies on includes the copy their phone keeps until Ovenlight next connects on it.
     */
    fun removalFromApp(copies: Boolean) = if (copies) R.string.sharing_remove_from_app_copies_message else R.string.sharing_remove_from_app_message

    /** Removing someone from every app. */
    fun removal(copies: Boolean) = if (copies) R.string.people_remove_copies_message else R.string.people_remove_message

    /** Removing one of someone's devices. */
    fun removalOfDevice(copies: Boolean) = if (copies) R.string.person_remove_device_copies_message else R.string.person_remove_device_message

    const val cancelReview = "A review under way needs this invite. Once it’s canceled, the reviewer can’t join."

    /** What a removal adds when the person has unused invites, [to] that app alone when it names one; a review invite is said so, as canceling it alone is. */
    fun invitesCanceled(review: Boolean, to: String? = null) =
        " Their unused invites${to?.let { " to $it" } ?: ""} are canceled too." + if (review) " $cancelReview" else ""

    /** The same, when removing the person from [app] (named [appName]), or from every app, cancels an open invite. */
    fun invitesCanceled(guests: AdminGuestList?, person: String, app: String? = null, appName: String? = null) =
        if (guests?.hasOpenInvites(person, app) == true) invitesCanceled(review = guests.hasOpenInvites(person, app, review = true), to = appName) else ""

    /**
     * What a removal adds, before [invitesCanceled], when the people removed joined through
     * [links] group links still open: the connector cancels those with the removal.
     */
    fun groupLinksCanceled(links: Int) = when (links) {
        0 -> ""
        1 -> " The group link they joined with is canceled, so no one else can join with it."
        else -> " The group links they joined with are canceled, so no one else can join with them."
    }

    const val thisIsSomeoneElse = "This is someone else…"
    const val someoneYouShareWith = "Someone you share with"
    const val someoneNew = "Someone new"

    /** Why a typed name waits: [listed] when the person is among those to choose, [place] where the list is. */
    fun namesakeWarning(namesake: GuestPerson, listed: Boolean, place: String) =
        if (listed) "${namesake.name} is already in the list $place. Choose them there, or use a name that tells them apart, like ${namesake.name} L."
        else "${namesake.name} already has an invite. Use a name that tells them apart, like ${namesake.name} L."

    /** The name typed for a device's move is its own person's, who has the device, not an invite. */
    fun ownNameWarning(person: GuestPerson) = "${person.name} already has this device. To move it to another ${person.name}, use a name that tells them apart, like ${person.name} L."
    const val move = "Move"

    /**
     * A guest device as the owner knows it: whose it is, and when it joined when they have
     * several. Its name in the network is random, and would say nothing.
     */
    fun device(person: String, joined: Instant?, zone: ZoneId = ZoneId.systemDefault()): String {
        val device = "$person’s device"
        return joined?.let { "$device from ${monthDay.format(it.atZone(zone))}" } ?: device
    }
    fun moveTitle(device: String) = "Who uses $device?"
    fun moveReason(device: String, to: String) = "Move $device to $to"

    /**
     * The move sheet's footer, for moving [deviceID] from [person] to [target] (null for someone
     * new). The connector keeps the person when their only device ever, removed records included,
     * moves to someone new: a rename, so the apps keep what it did.
     */
    fun moveFooter(device: String, deviceID: String, person: GuestPerson, target: GuestPerson?, list: AdminGuestList): String {
        val only = list.guests.filter { it.person == person.id }.map { it.deviceId }.toSet() == setOf(deviceID)
        return when {
            only && target == null -> "$device moves with all its apps. Apps see the new name from now on, and keep what was done on this device."
            only -> "$device moves with all its apps. Apps see ${target!!.name} from now on. What was done in an app on this device stays behind."
            else -> "$device moves with all its apps. Apps see the new person from now on. What was done in an app as ${person.name} stays with ${person.name}."
        }
    }

    /** "Oct 14", as iOS's abbreviated month and day. */
    private val monthDay = DateTimeFormatter.ofPattern("MMM d", Locale.US)
}

/** Asks before removing someone, saying what the removal does in [message]. */
@Composable
internal fun RemoveConfirmation(title: String, message: String, onDismiss: () -> Unit, remove: () -> Unit) =
    Confirmation(title, message, stringResource(R.string.sharing_remove), onDismiss, action = remove)

/** The owner's People & sharing. */
object SharingList {
    /** The command, in the not-shareable footer and Share's screen, that starts sharing an app on its computer. */
    fun shareCommand(slug: String) = "ovenlight share $slug"

    /** The command, in the share footer, that lets guests' phones keep a copy of an app. */
    fun keepWarmCommand(slug: String) = "ovenlight publish --slug $slug --keep-warm everyone"

    /**
     * How many of the tailnet's tagged devices, which Tailscale's plans count, the owner's
     * shareable apps and guests' devices take. Null before a connector has counted them.
     */
    fun taggedDevices(machines: List<OwnerSharing.Machine>): String? {
        val counts = machines.mapNotNull { it.guests.taggedDevices }
        val all = counts.maxOfOrNull { it.tailnet } ?: return null
        val used = minOf(counts.sumOf { it.apps + it.guests }, all)
        if (used <= 0) return null
        val share = when {
            used < all -> "$used of the $all tagged devices"
            used == 1L -> "the only tagged device"
            else -> "all $all tagged devices"
        }
        return "Your shareable apps and your guests’ devices use $share in your Tailscale network. Tailscale’s plans include a set number and charge for more."
    }

    /** How many of [feedback] are newer than [seen], the newest an inbox showed when last opened: all of them before it ever was. */
    fun newFeedback(feedback: List<AdminFeedback>, seen: Instant?): Int = feedback.count { seen == null || it.at > seen }

    /** Where [seen] is kept, iOS's name for it. */
    const val FEEDBACK_SEEN_KEY = "feedbackSeenUntil"
}

/**
 * What the sharing screens show and do, from the model (see [sharingState]), so tests can drive
 * them without an [AppModel]. Admin credentials never leave the computers: Ovenlight asks each
 * connector over the owner's own node.
 */
data class SharingState(
    val machines: StateFlow<List<OwnerSharing.Machine>>,
    /** What Pilot Light last read from each computer, which names it for a heading. */
    val computers: StateFlow<Map<String, PilotLightComputer>> = MutableStateFlow(emptyMap()),
    /** The owner is connected, which the admin API needs. */
    val isAvailable: Boolean = true,
    /** The owner's node, for what Share says while it isn't connected. */
    val ownerState: NodeState = NodeState.Ready,
    /** Nothing listed yet, and a refresh under way. */
    val isLoading: Boolean = false,
    val problem: String? = null,
    /** The owner's own app at a connector app's host, for its icon. */
    val localApp: (AdminApp) -> WebApp? = { null },
    /** Goes up with each icon saved, so a refreshed icon redraws. */
    val iconRevisions: Map<UUID, Int> = emptyMap(),
    val icon: (WebApp) -> Bitmap? = { null },
    /** The newest feedback an inbox showed when last opened (see [SharingList.newFeedback]). */
    val feedbackSeen: Instant? = null,
    val seeFeedback: (Instant) -> Unit = {},
    val refresh: suspend () -> Unit = {},
    /** The step past Not connected ([NotConnectedStep.of]), and what its tap does. */
    val notConnected: NotConnectedStep? = null,
    val takeStep: (NotConnectedStep) -> Unit = {},
    val refreshIfStale: suspend () -> Unit = {},
    val client: (OwnerSharing.Machine) -> AdminClient? = { null },
    /** The screen lock again, before anything that changes who can open an app (see UnlockPrompt.confirm). */
    val confirm: suspend (reason: String) -> Boolean = { true },
    /** Opens the invite composer: for someone new or already shared with, or another device for [person]. */
    val compose: (OwnerSharing.Machine, AdminApp, person: GuestPerson?) -> Unit = { _, _, _ -> },
    val openLink: (URI) -> Unit = {},
) {
    /**
     * Asks [machine]'s connector for a change: the connector's first problem, or Couldn't reach
     * when there's no connection to it, or null.
     */
    suspend fun send(machine: OwnerSharing.Machine?, call: suspend (AdminClient) -> List<String>?): String? {
        val client = machine?.let(client)
        return try {
            if (client == null) AdminError.Unreachable.message else call(client)?.firstOrNull()
        } catch (failure: AdminError) {
            failure.message
        }
    }

    /** [send], then lists again. */
    suspend fun change(machine: OwnerSharing.Machine?, call: suspend (AdminClient) -> List<String>?): String? {
        val problem = send(machine, call)
        refresh()
        return problem
    }
}

/** The step past People & sharing's Not connected, by the owner's node, as the launcher's card offers it. */
sealed interface NotConnectedStep {
    /** At its sign-in: one tap to the page. */
    data class SignIn(val url: URI) : NotConnectedStep

    /** Waiting for its approval: the Machines page. */
    data object Approve : NotConnectedStep

    /** On its way, or a sign-in control took before its netmap ([NodeState.landed]) while its wait runs: progress. */
    data object Busy : NotConnectedStep

    /** Off or failed ([NodeState.isOff]), or a landed sign-in past its wait: Try again, which waits again ([NodeManager.restart]). */
    data object TryAgain : NotConnectedStep

    /** Stuck, which only a relaunch ends: what to do, with no button. */
    data object Stuck : NotConnectedStep

    companion object {
        fun of(ownerEnabled: Boolean, state: NodeState, signInPending: Boolean = false): NotConnectedStep? = when {
            !ownerEnabled || state == NodeState.Ready -> null
            state is NodeState.NeedsLogin -> state.url?.let(::SignIn) ?: if (signInPending) Busy else TryAgain
            state == NodeState.AwaitingApproval -> Approve
            state.isStuck -> Stuck
            state.isOff -> TryAgain
            else -> Busy
        }
    }
}

/** The model's sharing, for the screens and the composer. */
@Composable
fun sharingState(model: AppModel): SharingState {
    val context = LocalContext.current
    val activity = LocalActivity.current as? MainActivity
    val sharing = model.sharing
    val machines by sharing.machines.collectAsState()
    val loading by sharing.isLoading.collectAsState()
    val problem by sharing.problem.collectAsState()
    val apps by model.registry.appsFlow.collectAsState()
    val iconRevisions by model.registry.iconRevisions.collectAsState()
    val ownerEnabled by model.nodes.ownerEnabled.collectAsState()
    val ownerState by model.nodes.owner.state.collectAsState()
    val signInStage by model.nodes.signInStage.collectAsState()
    val scope = rememberCoroutineScope()
    val preferences = remember { PreferencesStore(context) }
    var feedbackSeen by remember { mutableStateOf(preferences.getString(SharingList.FEEDBACK_SEEN_KEY)?.let(AdminAPI::parseDate)) }
    return SharingState(
        sharing.machines,
        computers = model.pilotLight.computerStates,
        isAvailable = ownerEnabled && ownerState == NodeState.Ready,
        ownerState = ownerState,
        // Once a pass failed, its problem shows rather than a spinner while the next one runs.
        isLoading = loading && machines.isEmpty() && problem == null,
        problem = problem,
        localApp = { admin -> apps.firstOrNull { !it.isShared && Discovery.normalizedHost(it.host) == admin.host } },
        iconRevisions = iconRevisions,
        icon = { IconDecoder.load(model.registry.iconFile(it)) },
        feedbackSeen = feedbackSeen,
        seeFeedback = { newest ->
            if (feedbackSeen?.let { newest > it } != false) {
                feedbackSeen = newest
                preferences.putString(SharingList.FEEDBACK_SEEN_KEY, newest.toString())
            }
        },
        refresh = { sharing.refresh(model.registry.apps) },
        notConnected = NotConnectedStep.of(ownerEnabled, ownerState, signInStage != NodeManager.SignInStage.None),
        takeStep = { step ->
            when (step) {
                is NotConnectedStep.SignIn -> model.router.present(RootSheet.Login(step.url))
                NotConnectedStep.Approve -> model.router.present(RootSheet.Approve)
                NotConnectedStep.TryAgain -> scope.launch { model.nodes.restart() }
                NotConnectedStep.Busy, NotConnectedStep.Stuck -> Unit
            }
        },
        refreshIfStale = { sharing.refreshIfStale(model.registry.apps) },
        client = sharing::client,
        confirm = { reason -> activity?.confirmOwner(reason) ?: false },
        compose = { machine, app, person -> model.composer.value = InviteComposer(machine, app, person) },
        openLink = { CustomTabs.open(context, it, model.lifecycle) },
    )
}

/** The pages of People & sharing, each over the one it was opened from. */
sealed interface SharingPage {
    data object List : SharingPage

    data class App(val machineID: String, val slug: String) : SharingPage

    data object People : SharingPage

    data class Person(val machineID: String, val personID: String) : SharingPage

    /** Feedback across computers, or one app's. */
    data class Feedback(val machineID: String? = null, val slug: String? = null) : SharingPage

    data class FeedbackItem(val machineID: String, val id: String) : SharingPage
}

/**
 * Where People & sharing is: its pages, from the list or one app's people, how far each is
 * scrolled, and the selection in People and the move open on a person's page. The router's sheet holds it, so the lock, which takes
 * the screen apart, keeps it (as [JoinRequest] keeps the join screen's invite).
 */
@Stable
class SharingPlace(root: SharingPage) {
    val pages = mutableStateListOf(root)
    var selecting by mutableStateOf(false)
    internal val selection = mutableStateListOf<PersonRef>()

    /** The device move open on a person's page, with the machine and person as they were when it opened. */
    internal var moving by mutableStateOf<Moving?>(null)

    // Each page keeps its place while others open over it, as Settings does under Acknowledgements.
    internal val scrolls = mutableMapOf<SharingPage, ScrollState>()
    internal val lists = mutableMapOf<SharingPage, LazyListState>()
}

/** People & sharing from the model, at [place]. */
@Composable
fun SharingView(model: AppModel, place: SharingPlace, onClose: () -> Unit) = SharingScreen(sharingState(model), place, onClose, model.scope)

/**
 * People & sharing, and the pages it opens. Changes run in [scope], which outlives the screen, so
 * a removal confirmed with the screen lock finishes even if the screen closes.
 */
@Composable
fun SharingScreen(state: SharingState, place: SharingPlace, onClose: () -> Unit, scope: CoroutineScope) {
    val pages = place.pages
    val shots = remember { ScreenshotCache() }
    // A quick second tap on the same row doesn't push its page twice.
    val open: (SharingPage) -> Unit = { if (pages.lastOrNull() != it) pages += it }
    val back = { if (pages.size > 1) pages.removeAt(pages.lastIndex) else onClose() }
    PageStack(pages) { page ->
        val scroll = place.scrolls.getOrPut(page) { ScrollState(0) }
        // Only while it's on top: a removal's round trip can end after the page was left.
        val leave = { if (pages.lastOrNull() == page) back() }
        when (page) {
            SharingPage.List -> SharingListPage(state, scroll, open, leave)
            is SharingPage.App -> SharingAppPage(state, page, scroll, open, leave, scope)
            SharingPage.People -> SharingPeopleList(state, place, scroll, open, leave, scope)
            is SharingPage.Person -> SharingPersonView(state, page, place, scroll, leave, scope)
            is SharingPage.Feedback -> FeedbackInbox(state, page, place.lists.getOrPut(page) { LazyListState() }, shots, open, leave)
            is SharingPage.FeedbackItem -> FeedbackDetail(state, page, scroll, shots, leave)
        }
    }
}

/**
 * Pages over pages within one screen: each slides in over the one before, as Settings opens
 * Acknowledgements, and Back, with its preview under the finger, slides the top one away.
 */
@Composable
internal fun <T : Any> PageStack(pages: SnapshotStateList<T>, content: @Composable (T) -> Unit) {
    val top = pages.last()
    val state = remember { SeekableTransitionState(top) }
    LaunchedEffect(top) { state.animateTo(top, screenCurve) }
    val scope = rememberCoroutineScope()
    PredictiveBackHandler(pages.size > 1) { events ->
        // A page can go some other way mid-gesture (a person removed, say), so the one below is read each time.
        try {
            events.collect { event -> pages.getOrNull(pages.size - 2)?.let { state.seekTo(event.progress, targetState = it) } }
            if (pages.size > 1) pages.removeAt(pages.lastIndex)
        } catch (cancelled: CancellationException) {
            scope.launch { state.animateTo(pages.last(), screenCurve) }
            throw cancelled
        }
    }
    rememberTransition(state, label = "pages").AnimatedContent(
        transitionSpec = {
            // A page going away is no longer in the stack, or is above the one it reveals.
            val from = pages.indexOf(initialState)
            if (from >= 0 && from < pages.indexOf(targetState)) {
                slideInHorizontally(screenTween()) { it } togetherWith slideOutHorizontally(screenTween()) { -it / 3 }
            } else {
                (slideInHorizontally(screenTween()) { -it / 3 } togetherWith slideOutHorizontally(screenTween()) { it }).apply { targetContentZIndex = -1f }
            } using SizeTransform(clip = false)
        },
    ) { content(it) }
}

@Composable
private fun SharingListPage(state: SharingState, scroll: ScrollState, open: (SharingPage) -> Unit, back: () -> Unit) {
    val machines by state.machines.collectAsState()
    val computers by state.computers.collectAsState()
    val feedbackCount = SharingList.newFeedback(machines.flatMap { it.feedback }, state.feedbackSeen)
    val peopleCount = machines.sumOf { GuestPerson.all(it.guests.guests).size }
    LaunchedEffect(Unit) { state.refresh() }
    GroupedScreen(stringResource(R.string.launcher_people_sharing), onBack = back, scroll = scroll, refresh = state.refresh) {
        Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
            when {
                !state.isAvailable -> NotConnected(state)
                state.isLoading -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                machines.isEmpty() -> Unavailable(stringResource(R.string.sharing_no_computers), state.problem ?: stringResource(R.string.sharing_no_computers_detail))
            }
            for (machine in machines) {
                SettingsGroup(header = if (machines.size > 1) machine.title(computers) else stringResource(R.string.sharing_apps), footer = machine.problem?.let { { Footer(it) } }) {
                    for (app in machine.apps) {
                        row(app.slug) { shape ->
                            SettingsRow(
                                shape, app.name, supporting = appSummary(app, connected = state.isAvailable), leading = { AdminAppIcon(state, app) },
                                onClick = { open(SharingPage.App(machine.id, app.slug)) },
                            )
                        }
                    }
                }
            }
            if (machines.isNotEmpty()) {
                val tagged = SharingList.taggedDevices(machines)
                SettingsGroup(footer = tagged?.let { { TaggedDevicesFooter(it, state.openLink) } }) {
                    if (peopleCount > 0) {
                        row { shape ->
                            SettingsRow(shape, stringResource(R.string.sharing_people), leading = { IconIn40(R.drawable.ic_group) }, trailing = { Count(peopleCount) }, onClick = { open(SharingPage.People) })
                        }
                    }
                    row { shape ->
                        SettingsRow(
                            shape, stringResource(R.string.sharing_feedback), leading = { IconIn40(R.drawable.ic_feedback) },
                            trailing = if (feedbackCount > 0) ({ Count(feedbackCount) }) else null, onClick = { open(SharingPage.Feedback()) },
                        )
                    }
                }
            }
        }
    }
}

/** A row's glyph in the 40 dp an app's icon takes beside it, so the rows' text lines up. */
@Composable
private fun IconIn40(icon: Int) = Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { Icon(painterResource(icon), contentDescription = null) }

/** How to make an app shareable, with the command in code type, selectable to copy. */
@Composable
private fun NotShareableFooter(slug: String) = CommandFooter(stringResource(R.string.sharing_not_shareable_footer, slug), SharingList.shareCommand(slug))

/** A footer that ends in a command to run on the app's computer, set in monospace and selectable. */
@Composable
private fun CommandFooter(text: String, command: String) {
    val annotated = remember(text, command) { withCommand(text, command) }
    SelectionContainer {
        Text(annotated, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
    }
}

/** [text] with its first [command] in monospace, as it's typed. */
internal fun withCommand(text: String, command: String) = buildAnnotatedString {
    append(text)
    val start = text.indexOf(command)
    if (start >= 0) addStyle(SpanStyle(fontFamily = FontFamily.Monospace), start, start + command.length)
}

/** "Online · 2 people", or who it's for when it isn't shareable. Not [connected], the last answer's reachability is old news, so only who it's for. */
@Composable
private fun appSummary(app: AdminApp, connected: Boolean): String {
    val people = when {
        !app.shareable -> stringResource(R.string.sharing_only_you)
        app.guests == 0L -> stringResource(R.string.sharing_no_one_yet)
        else -> englishPluralResource(R.plurals.sharing_people_count, app.guests.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), app.guests)
    }
    if (!connected) return people
    return stringResource(if (app.online) R.string.sharing_online else R.string.sharing_offline) + " · " + people
}

/** The tagged devices, with Learn more opening Tailscale's pricing in a Custom Tab, as Settings opens the privacy policy. */
@Composable
private fun TaggedDevicesFooter(text: String, openLink: (URI) -> Unit) {
    val link = stringResource(R.string.sharing_learn_more)
    val primary = MaterialTheme.colorScheme.primary
    val annotated = remember(text, link, primary) {
        buildAnnotatedString {
            append("$text ")
            val url = AppLinks.tailscalePricing
            withLink(LinkAnnotation.Url(url.toString(), TextLinkStyles(SpanStyle(color = primary, textDecoration = TextDecoration.Underline))) { openLink(url) }) { append(link) }
        }
    }
    Text(annotated, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
}

@Composable
private fun Count(count: Int) = Value("$count")

/** What a row says at its end. */
@Composable
private fun Value(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) = Text(text, style = MaterialTheme.typography.bodyMedium, color = color)

/** A connector's app with its icon from the launcher, or a plain tile when it isn't there. */
@Composable
internal fun AdminAppIcon(state: SharingState, app: AdminApp) {
    val local = state.localApp(app)
    val tile = local ?: WebApp(name = app.name, startURL = app.url?.let(::uri) ?: URI("https://${app.slug}.invalid/"))
    val image = local?.let { rememberIcon(it, state.iconRevisions[it.id] ?: 0, state.icon) }
    AppIconView(tile, image, 40.dp)
}

/**
 * Not connected, with the step past it ([NotConnectedStep]): a stuck node says what to do instead of
 * why, and one on its way says Connecting with progress alone, as Settings and Set up do.
 */
@Composable
private fun NotConnected(state: SharingState) {
    val step = state.notConnected
    val busy = step == NotConnectedStep.Busy
    val detail = when (step) {
        NotConnectedStep.Stuck -> ConnectionCopy.stuckBody
        NotConnectedStep.Busy -> null
        else -> stringResource(R.string.sharing_not_connected_detail)
    }
    val button = when (step) {
        is NotConnectedStep.SignIn -> stringResource(R.string.app_sign_in)
        NotConnectedStep.Approve -> stringResource(R.string.launcher_open_machines)
        NotConnectedStep.TryAgain -> stringResource(R.string.try_again)
        NotConnectedStep.Busy, NotConnectedStep.Stuck, null -> null
    }
    val title = if (busy) ConnectionCopy.connecting else stringResource(R.string.sharing_not_connected)
    Unavailable(title, detail, button, busy = busy, onStep = { step?.let(state.takeStep) })
}

/** When there's nothing to list: what, and why or what to do, with the next step's [button] or progress while [busy]. */
@Composable
internal fun Unavailable(title: String, detail: String? = null, button: String? = null, busy: Boolean = false, onStep: () -> Unit = {}) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.semantics(mergeDescendants = true) {}, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            detail?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center) }
        }
        // The next step, as the launcher's cards offer it.
        // In the button's height, so nothing moves as one gives way to the other.
        if (busy) Box(Modifier.padding(top = 24.dp).heightIn(min = 56.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        button?.let {
            Button(onClick = onStep, Modifier.padding(top = 24.dp).widthIn(max = 440.dp).fillMaxWidth().heightIn(min = 56.dp)) {
                Text(it, style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

/** What went wrong, above the rest of a page, and announced as it appears: TalkBack's focus is elsewhere. */
@Composable
internal fun SharingError(message: String) {
    Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        SettingsGroup {
            row { shape ->
                SettingsRow(shape, message, leading = { Icon(painterResource(R.drawable.ic_warning), contentDescription = null, tint = MaterialTheme.colorScheme.tertiary) })
            }
        }
    }
}

/** A row's more button, whose menu takes the place of iOS's swipe actions; [label] names the row for TalkBack. */
@Composable
internal fun RowMenu(label: String, items: @Composable ColumnScope.(close: () -> Unit) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(painterResource(R.drawable.ic_more_vert), contentDescription = stringResource(R.string.options, label))
        }
        RoundedMenu(expanded = expanded, onDismissRequest = { expanded = false }) { items { expanded = false } }
    }
}

/** One app: share it, and see and remove the people it's shared with. */
@Composable
private fun SharingAppPage(state: SharingState, page: SharingPage.App, scroll: ScrollState, open: (SharingPage) -> Unit, back: () -> Unit, scope: CoroutineScope) {
    val machines by state.machines.collectAsState()
    val machine = machines.firstOrNull { it.id == page.machineID }
    val app = machine?.apps?.firstOrNull { it.slug == page.slug }
    var removing by remember { mutableStateOf<GuestPerson?>(null) }
    var cancelingReview by remember { mutableStateOf<AdminInvite?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    // The change under way, said in the bar while the rows' menus wait for it.
    var working by remember { mutableStateOf<String?>(null) }
    val resources = LocalResources.current

    /** The group links still open that [person] joined this app through. */
    fun openGroups(person: GuestPerson) = machine?.guests?.openGroups(person.guests.filter { it.app == page.slug }).orEmpty()

    fun change(label: Int, work: suspend () -> String?) {
        scope.launch {
            working = resources.getString(label)
            try {
                error = work()
            } finally {
                working = null
            }
        }
    }

    fun cancel(invite: AdminInvite) {
        val on = machine ?: return
        change(R.string.sharing_canceling) {
            state.change(on) {
                it.cancelInvite(invite.id)
                null
            }
        }
    }
    LaunchedEffect(Unit) { state.refreshIfStale() }
    GroupedScreen(
        app?.name ?: stringResource(R.string.sharing_app), onBack = back, scroll = scroll,
        actions = { working?.let { LabeledProgress(it) } },
        refresh = {
            error = null
            state.refresh()
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
            if (machine == null || app == null) {
                return@Column state.problem?.let { Unavailable(stringResource(R.string.sharing_no_computers), it) } ?: Unavailable(stringResource(R.string.sharing_app_not_found))
            }
            val people = GuestPerson.all(machine.guests.guests.filter { it.app == page.slug })
            val invites = (machine.guests.invites + machine.guests.groupInvites)
                .filter { it.app == page.slug && (it.state == AdminInvite.sent || it.canceledWhy != null) }
            val feedback = SharingList.newFeedback(machine.feedback.filter { it.app == page.slug }, state.feedbackSeen)
            (error ?: machine.problem)?.let { SharingError(it) }
            SettingsGroup(
                footer = {
                    if (!app.shareable) {
                        NotShareableFooter(app.slug)
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Footer(stringResource(if (machine.guests.offersGroupInvites) R.string.sharing_share_footer_groups else R.string.sharing_share_footer))
                            if (app.guestsKeepCopies) {
                                Footer(stringResource(R.string.sharing_guests_keep_copies_footer, app.name))
                            } else if (app.keepWarm == "owner") {
                                // Never for off, the owner's own choice, which the command would undo.
                                CommandFooter(stringResource(R.string.sharing_owner_keeps_copies_footer, app.name, app.slug), SharingList.keepWarmCommand(app.slug))
                                Footer(stringResource(R.string.sharing_owner_starter_copy_footer, app.name))
                            }
                        }
                    }
                },
            ) {
                row { shape ->
                    if (app.shareable) {
                        SettingsRow(
                            shape, stringResource(R.string.sharing_share_app, app.name), icon = R.drawable.ic_share, color = MaterialTheme.colorScheme.primary,
                            onClick = { state.compose(machine, app, null) },
                        )
                    } else {
                        SettingsRow(shape, stringResource(R.string.sharing_only_for_you, app.name))
                    }
                }
            }
            if (app.shareable) {
                SettingsGroup(header = stringResource(R.string.sharing_people)) {
                    if (people.isEmpty()) row { shape -> SettingsRow(shape, stringResource(R.string.sharing_no_one_yet), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    for (person in people) {
                        row(person.id) { shape ->
                            SettingsRow(
                                shape, person.name, supporting = person.summary(machine.guests.openedSince),
                                trailing = if (working != null) null else ({
                                    RowMenu(person.name) { close ->
                                        AppMenuItem(close, stringResource(R.string.sharing_add_device_for, person.name), R.drawable.ic_add) { state.compose(machine, app, person) }
                                        // As the person's own page words it: "Remove Sam" alone takes Sam off every app.
                                        AppMenuItem(close, stringResource(R.string.person_reason_from, person.name, app.name), R.drawable.ic_person_remove, destructive = true) { removing = person }
                                    }
                                }),
                                onClick = { open(SharingPage.Person(machine.id, person.id)) },
                            )
                        }
                    }
                }
                if (invites.isNotEmpty()) {
                    SettingsGroup(header = stringResource(R.string.sharing_open_invites)) {
                        for (invite in invites) {
                            row(invite.id) { shape ->
                                val title = SharingCopy.inviteTitle(invite)
                                SettingsRow(
                                    shape, title, supporting = SharingCopy.inviteDetail(invite),
                                    // A link the connector canceled lists only to say why.
                                    trailing = if (invite.state != AdminInvite.sent || working != null) null else ({
                                        RowMenu(title) { close ->
                                            AppMenuItem(close, stringResource(R.string.sharing_cancel_invite), R.drawable.ic_close, destructive = true) {
                                                // Canceling a store review's invite would stall it: never in passing.
                                                if (invite.review == true) cancelingReview = invite else cancel(invite)
                                            }
                                        }
                                    }),
                                )
                            }
                        }
                    }
                }
            }
            SettingsGroup {
                row { shape ->
                    SettingsRow(
                        shape, stringResource(R.string.sharing_feedback), icon = R.drawable.ic_feedback,
                        trailing = if (feedback > 0) ({ Count(feedback) }) else null, onClick = { open(SharingPage.Feedback(machine.id, page.slug)) },
                    )
                }
            }
        }
    }
    val person = removing
    if (person != null && machine != null) {
        // As the iPhone says it: an app missing from the list isn't named by its slug, which people don't know.
        val appName = app?.name ?: "the app"
        RemoveConfirmation(
            stringResource(R.string.person_remove_from_title, person.name, appName),
            stringResource(SharingCopy.removalFromApp(app?.guestsKeepCopies == true), person.name, appName) +
                SharingCopy.groupLinksCanceled(openGroups(person).size) + SharingCopy.invitesCanceled(machine.guests, person.id, page.slug, appName),
            onDismiss = { removing = null },
        ) {
            scope.launch {
                if (!state.confirm(resources.getString(R.string.person_reason_from, person.name, appName))) return@launch
                change(R.string.people_removing) { state.change(machine) { client -> client.removeGuest(person, page.slug).errors } }
            }
        }
    }
    cancelingReview?.let { invite ->
        Confirmation(
            stringResource(R.string.sharing_cancel_review_title), SharingCopy.cancelReview,
            stringResource(R.string.sharing_cancel_invite), onDismiss = { cancelingReview = null }, cancel = stringResource(R.string.sharing_keep),
        ) { cancel(invite) }
    }
}

/**
 * Sharing one app while its dialog is open: who to invite, then the invite itself. The app
 * model holds it rather than the dialog, so the lock, which takes the screen apart, never loses
 * an invite's link, which is shown only once. It keeps the computer and app as they were when it
 * opened, so no refresh can empty it.
 */
@Stable
class InviteComposer(
    val machine: OwnerSharing.Machine,
    val app: AdminApp,
    /** Another device for someone already shared with; null for someone new or already shared with. */
    val person: GuestPerson? = null,
) {
    val name = TextFieldState()

    /** A group invite's label, on the form [grouping] shows. */
    val groupName = TextFieldState()

    /** The group form, or the person's again: either opens without the other's error. */
    var grouping: Boolean
        get() = groupForm
        set(value) {
            groupForm = value
            error = null
        }
    private var groupForm by mutableStateOf(false)
    var working by mutableStateOf(false)

    /** Why Create failed, until the form or its text changes: then it goes for good, so a namesake warning shows again. */
    var error by mutableStateOf<String?>(null)
        private set

    /** On both fields: an edit that changes the text takes the error away. A cursor move changes nothing. */
    val clearsError = InputTransformation { if (!asCharSequence().contentEquals(originalText)) error = null }

    var result by mutableStateOf<AdminShareResult?>(null)

    /** The invite was sent or its link copied, so closing loses nothing. */
    var linkUsed by mutableStateOf(false)

    /**
     * When the Sharesheet opened, to tell a copy made there from before it (System.currentTimeMillis). Held here,
     * with [linkUsed], so turning the phone or a recreated window doesn't forget it.
     */
    var sheetOpened by mutableStateOf<Long?>(null)

    /** An invite being made, or made and not sent yet, which a link must not close (iOS's `holdingLinks`). */
    val holdsLinks: Boolean get() = working || (result != null && !linkUsed)

    val trimmed: String get() = name.text.toString().trimmingWhitespaceAndNewlines()
    val choices: List<GuestPerson> get() = GuestPerson.invitable(machine.guests)

    /** Someone already shared with or invited who has the typed name. */
    val namesake: GuestPerson? get() = GuestPerson.namesake(trimmed, machine.guests)

    /** A new person's name, as Create takes it: one the connector takes ([InviteLink.guestName]). */
    val canCreate: Boolean get() = InviteLink.guestName(trimmed) != null && namesake == null

    val groupLabel: String get() = groupName.text.toString().trimmingWhitespaceAndNewlines()
    val canCreateGroup: Boolean get() = InviteLink.guestName(groupLabel) != null

    /**
     * Invites someone new by name, or, given [chosen], someone already shared with, or while
     * [grouping] a group by its label, once the screen lock says so.
     */
    suspend fun create(chosen: GuestPerson?, sharing: SharingState, reason: (who: String) -> String) {
        val group = grouping && chosen == null
        val who = if (group) groupLabel else chosen?.name ?: trimmed
        if ((chosen == null && InviteLink.guestName(who) == null) || (!group && chosen == null && namesake != null) || working) return
        // Without the phone's own connection no computer could answer, so it says so before the screen lock.
        if (!sharing.isAvailable && AppLoadGate.neverConnected(sharing.ownerState)) {
            error = ConnectionCopy.notConnected
            return
        }
        error = null
        if (!sharing.confirm(reason(who))) return
        val client = sharing.client(machine) ?: run {
            error = AdminError.Unreachable.message
            return
        }
        // The form and the words it's asked for: a failure for others, which a change already let go, says nothing.
        fun form() = grouping to (if (group) groupName else name).text.toString()
        val askedFor = form()
        working = true
        val made = try {
            when {
                group -> client.createGroupInvite(groupLabel, app.slug)
                chosen != null -> client.createInvite(chosen, app.slug)
                else -> client.createInvite(to = trimmed, app = app.slug)
            }
        } catch (failure: AdminError) {
            if (form() == askedFor) error = failure.message
            null
        } finally {
            working = false
        }
        if (made != null) {
            result = made
            sharing.refresh()
        }
    }
}

/** The invite composer over whatever opened it: People & sharing, an app's menu or an open app (see [InviteComposer]). */
@Composable
fun InviteComposerLayer(model: AppModel) {
    val composer by model.composer.collectAsState()
    val shown = composer ?: return
    InviteComposerDialog(shown, sharingState(model), model.scope, onDismiss = { if (model.composer.value === shown) model.composer.value = null })
}

/** Who to invite, then the invite itself, as a full-screen dialog; [scope] outlives it, as the composer does. */
@Composable
fun InviteComposerDialog(composer: InviteComposer, sharing: SharingState, scope: CoroutineScope, onDismiss: () -> Unit) {
    // As Send feedback: a stale keyboard's back callback would swallow the next Back.
    val keyboard = LocalSoftwareKeyboardController.current
    DisposableEffect(Unit) { onDispose { keyboard?.hide() } }
    // A new invite's link shows only here: closing before it's sent or copied asks first.
    var askingToClose by remember { mutableStateOf(false) }
    val close = { if (composer.result != null && !composer.linkUsed) askingToClose = true else onDismiss() }
    CoversPage()
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnBackPress = !composer.working),
    ) {
        FullScreenDialogBars()
        val result = composer.result
        if (result != null) InviteResultView(result, composer.app.name, composer, close) else InviteForm(composer, sharing, scope, onDismiss)
        if (askingToClose) {
            Confirmation(
                stringResource(R.string.sharing_close_unsent_title), stringResource(R.string.sharing_close_unsent_message),
                confirm = stringResource(R.string.close), onDismiss = { askingToClose = false },
                cancel = stringResource(R.string.sharing_keep), action = onDismiss,
            )
        }
    }
}

@Composable
private fun InviteForm(composer: InviteComposer, sharing: SharingState, scope: CoroutineScope, onDismiss: () -> Unit) {
    val resources = LocalResources.current
    val app = composer.app
    val error = composer.error
    fun create(chosen: GuestPerson?) = scope.launch {
        composer.create(chosen, sharing) { who -> resources.getString(R.string.sharing_reason_share, app.name, who) }
    }
    val target = composer.person
    if (composer.grouping) return GroupInviteForm(composer, create = { create(null) })
    GroupedScreen(
        // Not while the invite is made, whose link shows only here.
        stringResource(R.string.sharing_share_title, app.name), onBack = { if (!composer.working) onDismiss() }, scroll = rememberScrollState(),
        navigationIcon = R.drawable.ic_close, navigationLabel = stringResource(R.string.close),
        actions = {
            if (composer.working) {
                LabeledProgress(stringResource(R.string.sharing_creating))
            } else {
                TextButton(onClick = { create(target) }, enabled = target != null || composer.canCreate) { Text(stringResource(R.string.sharing_create)) }
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
            if (target != null) {
                SettingsGroup(
                    footer = {
                        // A failed Create is announced, as under the name field.
                        if (error != null) Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) { Footer(error) } else Footer(stringResource(R.string.sharing_adds_a_phone, target.name, app.name))
                    },
                ) {
                    row { shape -> SettingsRow(shape, target.name, trailing = { Value(target.devices) }) }
                }
                return@Column
            }
            NewPersonField(composer, onDone = { create(null) })
            val choices = composer.choices
            if (choices.isNotEmpty()) {
                SettingsGroup(header = stringResource(R.string.sharing_shared_with), footer = { Footer(stringResource(R.string.sharing_shared_with_footer)) }) {
                    for (person in choices) {
                        row(person.id) { shape ->
                            // Add a device is what the row does, in the action's color; the others say where they stand.
                            val adds = person.guests.any { it.app == app.slug }
                            val value = when {
                                adds -> stringResource(R.string.sharing_add_a_device)
                                person.guests.isEmpty() -> stringResource(R.string.sharing_invited)
                                else -> person.devices
                            }
                            SettingsRow(
                                shape, person.name, trailing = { if (adds) Value(value, MaterialTheme.colorScheme.primary) else Value(value) },
                                onClick = { if (!composer.working) create(person) },
                            )
                        }
                    }
                }
            }
            if (composer.machine.guests.offersGroupInvites) {
                SettingsGroup {
                    row { shape ->
                        SettingsRow(
                            shape, SharingCopy.inviteGroup, icon = R.drawable.ic_group, color = MaterialTheme.colorScheme.primary,
                            onClick = { if (!composer.working) composer.grouping = true },
                        )
                    }
                }
            }
        }
    }
}

/** One link for a group chat: its label, and what the link does. Back returns to inviting a person. */
@Composable
private fun GroupInviteForm(composer: InviteComposer, create: () -> Unit) {
    // Or why Create waits for another name.
    val error = composer.error ?: ConnectionCopy.nameProblem(composer.groupName.text.toString())
    BackHandler(!composer.working) { composer.grouping = false }
    GroupedScreen(
        SharingCopy.inviteGroup, onBack = { if (!composer.working) composer.grouping = false }, scroll = rememberScrollState(),
        actions = {
            if (composer.working) {
                LabeledProgress(stringResource(R.string.sharing_creating))
            } else {
                TextButton(onClick = create, enabled = composer.canCreateGroup) { Text(stringResource(R.string.sharing_create)) }
            }
        },
    ) {
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { focus.requestFocus() }
        OutlinedTextField(
            composer.groupName,
            label = { Text(SharingCopy.groupName) },
            placeholder = { Text(SharingCopy.groupNamePrompt) },
            inputTransformation = composer.clearsError,
            lineLimits = TextFieldLineLimits.SingleLine,
            isError = error != null,
            // A failed Create is announced.
            supportingText = { if (error != null) FieldWarning(error) else Text(SharingCopy.groupFooter) },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
            onKeyboardAction = { create() },
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
        )
    }
}

/** Someone new by name; under the field, what went wrong, a name already used, or what the name is for. */
@Composable
private fun NewPersonField(composer: InviteComposer, onDone: () -> Unit) {
    val app = composer.app
    val trimmed = composer.trimmed
    val namesake = composer.namesake
    // Or why Create waits for another name.
    val error = composer.error ?: ConnectionCopy.nameProblem(composer.name.text.toString())
    val focus = remember { FocusRequester() }
    // Here, in the dialog's own window, so the field is there to take focus.
    LaunchedEffect(Unit) { focus.requestFocus() }
    val supporting = when {
        namesake != null -> SharingCopy.namesakeWarning(namesake, listed = composer.choices.any { it.id == namesake.id }, place = "below")
        trimmed.isEmpty() -> stringResource(R.string.sharing_new_footer_they, app.name)
        else -> stringResource(R.string.sharing_new_footer_named, trimmed, app.name)
    }
    Column {
        Text(
            stringResource(R.string.sharing_someone_new), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp).semantics { heading() },
        )
        OutlinedTextField(
            composer.name,
            label = { Text(stringResource(R.string.sharing_their_name)) },
            inputTransformation = composer.clearsError,
            lineLimits = TextFieldLineLimits.SingleLine,
            isError = error != null || namesake != null,
            // A failed Create is announced, and so is a name someone has. The rest is guidance that changes as they type.
            supportingText = { if (error != null || namesake != null) FieldWarning(error ?: supporting) else Text(supporting) },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, autoCorrectEnabled = false, imeAction = ImeAction.Done),
            onKeyboardAction = { onDone() },
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
        )
    }
}

/** A fresh invite: its code for in person, and the link to send, shown this once. */
@Composable
private fun InviteResultView(result: AdminShareResult, appName: String, composer: InviteComposer, onDismiss: () -> Unit) {
    val used = { composer.linkUsed = true }
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val invite = result.invite
    var copied by remember { mutableStateOf(false) }
    val subject = stringResource(R.string.sharing_invite_subject, appName)
    val clipLabel = stringResource(R.string.invite_link)
    val code = remember(result.link) { result.link?.let(QRCode::image) }
    // The Sharesheet answers only for an app picked there: backing out of it sends nothing.
    val currentUsed by rememberUpdatedState(used)
    DisposableEffect(Unit) {
        val app = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = currentUsed()
        }
        ContextCompat.registerReceiver(app, receiver, IntentFilter(inviteSent(app)), ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { app.unregisterReceiver(receiver) }
    }
    // Before Android 15 its own Copy answers nothing either: a clip set since the Sharesheet opened
    // is the message it copied. Android lets Ovenlight see the clipboard only once its window has focus.
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(focused) {
        val since = composer.sheetOpened ?: return@LaunchedEffect
        if (focused && clipSetSince(context.getSystemService(ClipboardManager::class.java), since)) currentUsed()
    }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    // No title in the bar, which the display title says below; TalkBack still hears it as the pane changes.
    GroupedScreen(
        "", onBack = onDismiss, scroll = rememberScrollState(), navigationIcon = R.drawable.ic_close, navigationLabel = stringResource(R.string.close),
        paneTitle = stringResource(R.string.sharing_invite_title, invite.to),
    ) {
        // Free content, at the 24 margin: 8 inside GroupedScreen's 16, as Pilot Light's.
        Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(24.dp)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.sharing_invite_title, invite.to), Modifier.semantics { heading() }, style = OvenType.displayTitle, textAlign = TextAlign.Center)
                val at = clockTime(invite.expires.atZone(ZoneId.systemDefault()).toLocalTime(), DateFormat.is24HourFormat(context))
                Text(
                    if (invite.group) {
                        "${SharingCopy.groupPlaces(invite.places)} ${stringResource(R.string.sharing_expires_at, invite.expiresIn(), at)}"
                    } else {
                        stringResource(R.string.sharing_invite_expires, invite.expiresIn(), at)
                    },
                    style = MaterialTheme.typography.bodyMedium, color = muted, textAlign = TextAlign.Center,
                )
            }
            if (code != null) {
                val plate = RoundedCornerShape(20.dp)
                val image = remember(code) { code.asImageBitmap() }
                // Black on white in dark mode too, so any camera reads it.
                Image(
                    image, contentDescription = stringResource(R.string.sharing_invite_code), filterQuality = FilterQuality.None, contentScale = ContentScale.Fit,
                    modifier = Modifier.widthIn(max = 260.dp).fillMaxWidth().aspectRatio(1f).clip(plate).background(Color.White)
                        .border(0.5.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f), plate).padding(16.dp),
                )
                Text(stringResource(R.string.sharing_in_person), style = MaterialTheme.typography.bodySmall, color = muted, textAlign = TextAlign.Center)
            }
            Column(Modifier.widthIn(max = 400.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = {
                        composer.sheetOpened = System.currentTimeMillis()
                        sendInvite(context, result.message, subject)
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(R.drawable.ic_share), contentDescription = null)
                        Text(stringResource(R.string.sharing_send_invite), style = MaterialTheme.typography.titleMedium)
                    }
                }
                FilledTonalButton(
                    onClick = {
                        used()
                        copyLink(context, clipLabel, result.link.orEmpty())
                        if (!copied) haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                        copied = true
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(if (copied) R.drawable.ic_check else R.drawable.ic_content_copy), contentDescription = null)
                        // Announced as it turns to Copied, which Android 12 and earlier don't confirm.
                        Text(
                            stringResource(if (copied) R.string.sharing_copied else R.string.sharing_copy_link), style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
            }
            Text(
                if (invite.group) SharingCopy.groupResult(appName) else stringResource(R.string.sharing_invite_footer, invite.to, appName),
                style = MaterialTheme.typography.bodySmall, color = muted, textAlign = TextAlign.Center)
        }
    }
}

/** What the Sharesheet broadcasts, to this app alone, once an app is picked there. */
private fun inviteSent(context: Context) = "${context.packageName}.INVITE_SENT"

/**
 * The invite through the Android Sharesheet: the connector's message, which ends with the link,
 * as its text, in a task of its own, since a target takes the person to another app. The link
 * rides only in that text, which no log line shows.
 */
private fun sendInvite(context: Context, message: String, subject: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, message)
        .putExtra(Intent.EXTRA_SUBJECT, subject).putExtra(Intent.EXTRA_TITLE, subject)
    val picked = PendingIntent.getBroadcast(
        context, 0, Intent(inviteSent(context)).setPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    context.startOrFalse(Intent.createChooser(send, null, picked.intentSender).leavingOutShare(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** Whether a clip went on the clipboard at [since] (as System.currentTimeMillis) or after it. */
internal fun clipSetSince(clipboard: ClipboardManager, since: Long): Boolean = (clipboard.primaryClipDescription?.timestamp ?: 0L) >= since

/**
 * The link on the clipboard, marked sensitive so Android's clipboard preview hides it: it's a
 * live credential until used. Android can't expire it with the invite, as iOS does, so the
 * invite says to send it privately.
 */
private fun copyLink(context: Context, label: String, link: String) {
    val clip = ClipData.newPlainText(label, link)
    // ClipDescription.EXTRA_IS_SENSITIVE (Android 13) by its value, which keyboards such as Gboard read before 13 too.
    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

object QRCode {
    /** [text] as a QR code (error correction M), one pixel to a module, for drawing larger without smoothing. */
    fun image(text: String): Bitmap? {
        val matrix = try {
            // The plate around it is the quiet zone.
            QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 0))
        } catch (_: WriterException) {
            return null
        }
        val pixels = IntArray(matrix.width * matrix.height) { if (matrix[it % matrix.width, it / matrix.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
        return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
    }
}

/** Notes and screenshots people sent from Ovenlight, newest first, across computers or for one app. */
@Composable
private fun FeedbackInbox(state: SharingState, page: SharingPage.Feedback, list: LazyListState, shots: ScreenshotCache, open: (SharingPage) -> Unit, back: () -> Unit) {
    val machines by state.machines.collectAsState()
    val items = machines.flatMap { machine -> machine.feedback.map { machine to it } }
        .filter { (machine, item) -> page.machineID == null || (machine.id == page.machineID && item.app == page.slug) }
        .sortedByDescending { it.second.at }
    // Up to a hundred a computer: each row's thumbnail is fetched as it comes into view, through
    // one client a computer.
    val clients = remember(machines) { machines.associate { it.id to state.client(it) } }
    val direction = LocalLayoutDirection.current
    // Opened, it's seen up to its newest, and the list's count starts over from there. One app's
    // inbox leaves the mark where it is while another app has feedback from before that newest
    // not seen yet, whose count moving it would lose.
    val newest = items.firstOrNull()?.second?.at
    val others = if (page.machineID == null) emptyList() else machines.flatMap { machine -> machine.feedback.filter { machine.id != page.machineID || it.app != page.slug } }
    LaunchedEffect(newest) {
        if (newest != null && SharingList.newFeedback(others.filter { it.at <= newest }, state.feedbackSeen) == 0) state.seeFeedback(newest)
    }
    GroupedScreen(stringResource(R.string.sharing_feedback), onBack = back, refresh = state.refresh) { padding ->
        if (items.isEmpty()) {
            // Scrolls, so it pulls to refresh too.
            return@GroupedScreen Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding)) {
                Unavailable(stringResource(R.string.feedback_inbox_none), stringResource(R.string.feedback_inbox_none_detail))
            }
        }
        val outer = MaterialTheme.shapes.large
        val inner = MaterialTheme.shapes.extraSmall
        LazyColumn(
            Modifier.fillMaxSize(), state = list,
            contentPadding = PaddingValues(
                start = padding.calculateStartPadding(direction) + 16.dp, top = padding.calculateTopPadding(),
                end = padding.calculateEndPadding(direction) + 16.dp, bottom = padding.calculateBottomPadding(),
            ),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            itemsIndexed(items, key = { _, (machine, item) -> "${machine.id}/${item.id}" }) { index, (machine, item) ->
                Box(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
                    SettingsRow(
                        segmentShape(index, items.size, outer, inner), item.note.ifEmpty { stringResource(R.string.feedback_inbox_screenshot_only) },
                        supporting = feedbackMeta(machine, item),
                        color = if (item.note.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified, maxLines = 3,
                        leading = if (item.hasScreenshot) ({ Thumbnail(item, shots, clients[machine.id]) }) else null,
                        onClick = { open(SharingPage.FeedbackItem(machine.id, item.id)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun Thumbnail(item: AdminFeedback, shots: ScreenshotCache, client: AdminClient?) {
    LaunchedEffect(item.id, client != null) { shots.load(item.id, ScreenshotCache.Size.Thumbnail, client) }
    val shape = RoundedCornerShape(6.dp)
    val image = shots.image(item.id, ScreenshotCache.Size.Thumbnail)
    val bitmap = remember(image) { image?.asImageBitmap() }
    Box(
        Modifier.size(44.dp, 72.dp).clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .border(0.5.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f), shape),
    ) {
        bitmap?.let { Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(44.dp, 72.dp)) }
    }
}

/** "Sam · House Guide · 2 hours ago". */
@Composable
private fun feedbackMeta(machine: OwnerSharing.Machine, item: AdminFeedback): String {
    val app = machine.apps.firstOrNull { it.slug == item.app }?.name ?: item.app
    val you = stringResource(R.string.feedback_inbox_you)
    // A group joiner types their own name: one that reads as the owner's is marked as a guest's.
    val who = when {
        !item.isFromGuest -> you
        GuestPerson.sameName(item.from, you) -> stringResource(R.string.feedback_inbox_guest_named_you, item.from)
        else -> item.from
    }
    return "$who · $app · ${RelativePhrase.relative(item.at, Instant.now(), ZoneId.systemDefault(), RelativePhrase.allUnits)}"
}

/** One piece of feedback: the note, who sent it from where, and the screenshot. */
@Composable
private fun FeedbackDetail(state: SharingState, page: SharingPage.FeedbackItem, scroll: ScrollState, shots: ScreenshotCache, back: () -> Unit) {
    val machines by state.machines.collectAsState()
    val machine = machines.firstOrNull { it.id == page.machineID }
    val item = machine?.feedback?.firstOrNull { it.id == page.id }
    val context = LocalContext.current
    val client = remember(machine) { machine?.let { state.client(it) } }
    LaunchedEffect(item?.id, client != null) { if (item != null) shots.load(item.id, ScreenshotCache.Size.Screen, client) }
    DisposableEffect(page.id) { onDispose { shots.release(page.id) } }
    val title = item?.let { found -> machine.apps.firstOrNull { it.slug == found.app }?.name ?: found.app } ?: stringResource(R.string.sharing_feedback)
    val scope = rememberCoroutineScope()
    GroupedScreen(title, onBack = back, scroll = scroll) {
        if (item == null) {
            state.problem?.let { Unavailable(stringResource(R.string.sharing_no_computers), it) } ?: Unavailable(stringResource(R.string.feedback_inbox_not_found))
            return@GroupedScreen
        }
        Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (item.note.isNotEmpty()) SelectionContainer { Text(item.note, style = MaterialTheme.typography.bodyLarge) }
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val small = MaterialTheme.typography.bodySmall
                    val muted = MaterialTheme.colorScheme.onSurfaceVariant
                    Text(stringResource(if (item.isFromGuest) R.string.feedback_inbox_from_guest else R.string.feedback_inbox_from, item.from), style = small, color = muted)
                    item.device?.takeIf { it.isNotEmpty() }?.let { Text(it, style = small, color = muted) }
                    Text(sentAt(context, item.at), style = small, color = muted)
                    item.pageUrl?.takeIf { it.isNotEmpty() }?.let { Text(it, style = small, color = muted, maxLines = 2) }
                }
            }
            if (item.hasScreenshot) {
                // The row's thumbnail stands in while the full one comes: the same shape, so nothing moves.
                val screen = ScreenshotCache.Size.Screen
                val image = shots.image(item.id, screen) ?: shots.image(item.id, ScreenshotCache.Size.Thumbnail)?.takeUnless { shots.failed(item.id, screen) }
                val bitmap = remember(image) { image?.asImageBitmap() }
                if (bitmap != null) {
                    val shape = RoundedCornerShape(14.dp)
                    // A crafted shape, far taller than wide, would ask the scrolling column for a height Compose can't represent.
                    Image(
                        bitmap, contentDescription = stringResource(R.string.feedback_inbox_screenshot), contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxWidth().aspectRatio((bitmap.width.toFloat() / bitmap.height).coerceIn(0.125f, 8f)).clip(shape)
                            .border(0.5.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f), shape),
                    )
                } else {
                    Box(Modifier.fillMaxWidth().heightIn(min = 200.dp), contentAlignment = Alignment.Center) {
                        if (shots.failed(item.id, screen)) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(stringResource(R.string.feedback_inbox_screenshot_failed), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                TextButton(onClick = { scope.launch { shots.load(item.id, screen, client) } }) { Text(stringResource(R.string.try_again)) }
                            }
                        } else {
                            CircularProgressIndicator()
                        }
                    }
                }
            }
        }
    }
}

/** "Oct 17, 2026 at 4:30 PM", or "at 16:30" on a phone set to 24-hour time. */
private fun sentAt(context: Context, at: Instant): String {
    val local = at.atZone(ZoneId.systemDefault())
    return "${DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US).format(local)} at ${clockTime(local.toLocalTime(), DateFormat.is24HourFormat(context))}"
}

/**
 * Screenshots fetched from the connectors while People & sharing is open: small for the list, up
 * to 8 MB of them, and screen-sized for the one open, never at full size, since a guest chooses
 * what the connector stores.
 */
@Stable
class ScreenshotCache(
    /** A screenshot's bitmap from its bytes, at most [Size.pixels] on its long side, null when they don't decode. */
    private val decode: (ByteArray, Size) -> Bitmap? = { data, size -> IconDecoder.decode(data, size.pixels, maxSide = MAX_SIDE) },
    /** Where [decode] runs, off the main thread. */
    private val decodeOn: CoroutineContext = Dispatchers.Default,
) {
    /** The most pixels on the long side: a row's thumbnail, and the largest screen, rounded up. */
    enum class Size(val pixels: Int) {
        Thumbnail(240),
        Screen(3000),
    }

    private val thumbnails = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    /** Goes up with each thumbnail stored, so a row reading one redraws. */
    private var stored by mutableIntStateOf(0)

    /** The one screen-sized image, for the detail page showing it. */
    private var screen by mutableStateOf<Pair<String, Bitmap>?>(null)
    /** Each load under way, done when it ends. */
    private val loading = mutableMapOf<Pair<String, Size>, CompletableDeferred<Unit>>()
    /** The pages waiting on each load under way that another page started, each by its job, which a cancel ends at once. */
    private val waiting = mutableMapOf<Pair<String, Size>, MutableSet<Job>>()
    private val failures = mutableStateListOf<Pair<String, Size>>()

    fun image(id: String, size: Size): Bitmap? = when (size) {
        Size.Thumbnail -> stored.let { thumbnails[id] }
        Size.Screen -> screen?.takeIf { it.first == id }?.second
    }

    /** The last try to fetch or decode it failed. */
    fun failed(id: String, size: Size): Boolean = (id to size) in failures

    /** Its detail page closed: its screen-sized image goes. */
    fun release(id: String) {
        if (screen?.first == id) screen = null
    }

    suspend fun load(id: String, size: Size, client: AdminClient?) {
        val key = id to size
        if (image(id, size) != null) return
        // A page that asks while another's load is out waits on it, for as long as it stays open,
        // and fetches it itself if that load ended with its page: only an open page's load marks
        // a failure.
        while (true) {
            val out = loading[key] ?: break
            val waiter = currentCoroutineContext()[Job] ?: Job()
            waiting.getOrPut(key) { mutableSetOf() } += waiter
            try {
                out.await()
            } finally {
                waiting[key]?.let {
                    it -= waiter
                    if (it.isEmpty()) waiting -= key
                }
            }
            if (image(id, size) != null || key in failures) return
        }
        // No route to the computer for now: it fails, and the screen tries again once there is one.
        if (client == null) {
            if (key !in failures) failures += key
            return
        }
        val done = CompletableDeferred<Unit>()
        loading[key] = done
        failures -= key
        try {
            val data = try {
                client.screenshot(id)
            } catch (_: AdminError) {
                null
            }
            // Kept for a page waiting on it: a withContext that changes dispatcher throws away its
            // result in a cancelled coroutine, and one that stays on it doesn't.
            val image = data?.let { withContext(NonCancellable) { withContext(decodeOn) { decode(it, size) } } }
            // A page that went cancels its load, whose fetch may have ended with it: nothing failed,
            // and nothing kept unless an open page waits on it. A page that went counts as gone
            // from its cancel on, before its own wait runs again.
            if (!currentCoroutineContext().isActive && (image == null || waiting[key].orEmpty().none { it.isActive })) return
            when {
                image == null -> failures += key
                size == Size.Screen -> screen = id to image
                else -> {
                    thumbnails.put(id, image)
                    stored++
                }
            }
        } finally {
            loading -= key
            done.complete(Unit)
        }
    }

    private companion object {
        /** The longest side the connector stores (connector/feedback.go); decoding samples it down, never at full size. */
        const val MAX_SIDE = 8192
    }
}
