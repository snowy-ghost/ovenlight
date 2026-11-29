package com.snowyghost.ovenlight

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.net.URI
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch

/**
 * An invite to show in the join sheet: read from a link, or null for the Join with Invite entry
 * until it finds one. The router holds it, so the lock, which takes the screen apart, keeps it.
 */
class JoinRequest(invite: Result<InviteLink>? = null) {
    val id: UUID = UUID.randomUUID()
    var invite by mutableStateOf(invite)

    /** The link's invite, or why it isn't one ([InviteLink.ParseError]). */
    constructor(url: URI) : this(
        try {
            Result.success(InviteLink.parse(url))
        } catch (e: InviteLink.ParseError) {
            Result.failure(e)
        },
    )
}

/** What the join screen shows and what its buttons do, made from the model (see [JoinFlowView]), so tests can give it their own. */
data class JoinState(
    /** Invites being accepted this session. */
    val phases: Map<JoinKey, JoinPhase> = emptyMap(),
    /** What accepting an invite would do ([GuestManager.preflight]). */
    val preflight: (InviteLink) -> Preflight = { Preflight.Ready },
    val apps: List<WebApp> = emptyList(),
    /** Goes up with each icon saved, so a joined app's letter turns into its icon. */
    val iconRevisions: Map<UUID, Int> = emptyMap(),
    val icon: (WebApp) -> Bitmap? = { null },
    /** The phone has a camera to scan an invite code with. */
    val canScan: Boolean = false,
    /** Accepts an invite, with the name typed for a group invite. */
    val accept: (InviteLink, String?) -> Unit = { _, _ -> },
    /** Sends a group invite's claim again with another name, after the one typed was taken. */
    val rename: (InviteLink, String) -> Unit = { _, _ -> },
    /** What this phone is called in the invite's network ([GuestManager.knownName]). */
    val knownName: (InviteLink) -> String? = { null },
    val retry: (InviteLink) -> Unit = {},
    /** The app the invite's starter copy added, while its claim waits ([GuestManager.starterApp]). */
    val starterApp: (InviteLink) -> WebApp? = { null },
    /** Whether the invite borrows a known owner's name from another network ([GuestManager.borrowsAName]). */
    val borrowsAName: (InviteLink) -> Boolean = { false },
    /** Stop joining: withdraws from the invite, then calls its second argument. */
    val cancel: (InviteLink, () -> Unit) -> Unit = { _, done -> done() },
    /** Whether the invite's key registered this phone ([GuestManager.registered]): then Stop joining asks first. */
    val registered: (InviteLink) -> Boolean = { false },
    val open: (WebApp) -> Unit = {},
)

/** The join screen (JoinFlowView in JoinViews.swift), from the model. */
@Composable
fun JoinFlowView(model: AppModel, request: JoinRequest, onClose: () -> Unit) {
    val context = LocalContext.current
    val guests = model.guests
    val registry = model.registry
    val nodes = model.nodes
    val phases by guests.phases.collectAsState()
    val apps by registry.appsFlow.collectAsState()
    val iconRevisions by registry.iconRevisions.collectAsState()
    // What a preflight reads, so its answer follows them.
    val memberships by nodes.memberships.membershipsFlow.collectAsState()
    val ownerEnabled by nodes.ownerEnabled.collectAsState()
    val ownerStatus by nodes.owner.status.collectAsState()
    val preflight = remember(apps, memberships, ownerEnabled, ownerStatus) { { invite: InviteLink -> guests.preflight(invite) } }
    val scope = model.scope
    JoinFlowScreen(
        request,
        JoinState(
            phases = phases, preflight = preflight, apps = apps, iconRevisions = iconRevisions,
            icon = { IconDecoder.load(registry.iconFile(it)) },
            canScan = remember { context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) },
            // The join goes on in the model's scope when the screen closes; the launcher shows it.
            accept = { invite, name -> scope.launch { guests.accept(invite, name) } },
            rename = { invite, name -> scope.launch { guests.rename(invite, name) } },
            knownName = guests::knownName,
            retry = { scope.launch { guests.retry(it) } },
            starterApp = guests::starterApp,
            borrowsAName = guests::borrowsAName,
            registered = guests::registered,
            cancel = { invite, done ->
                scope.launch {
                    guests.cancel(invite)
                    done()
                }
            },
            open = model.router::open,
        ),
        onClose,
    )
}

/**
 * The whole join on one screen, as iOS's one sheet: find the invite, confirm it, then follow
 * it through joining and the claim. A full-screen dialog's close button rather than a back
 * arrow, as Material has it for a task with text entry. Nothing in it names the network
 * underneath.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JoinFlowScreen(request: JoinRequest, state: JoinState, onClose: () -> Unit) {
    val background = LocalOvenColors.current.groupedBackground
    val title = ConnectionCopy.joinWithInvite
    val bar = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(bar.nestedScrollConnection).semantics { paneTitle = title },
        containerColor = background,
        topBar = {
            TopAppBar(
                title = { if (request.invite == null) Text(title) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.close))
                    }
                },
                colors = scrollingBarColors(background),
                scrollBehavior = bar,
            )
        },
    ) { bars ->
        Box(Modifier.fillMaxSize().padding(bars).consumeWindowInsets(bars).imePadding(), contentAlignment = Alignment.TopCenter) {
            val current = request.invite
            when {
                current == null -> InviteEntry(state.canScan, found = { request.invite = Result.success(it) })
                current.isSuccess -> JoinInvite(current.getOrThrow(), state, onClose)
                else -> CantUseInvite(current.exceptionOrNull()?.message.orEmpty(), tryAnother = { request.invite = null })
            }
        }
    }
}

/** Paste the link or type it, or scan its code (InviteEntryView). A link inside a whole pasted message counts. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun InviteEntry(canScan: Boolean, found: (InviteLink) -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val text = rememberTextFieldState()
    var error by remember { mutableStateOf<String?>(null) }
    var scanning by remember { mutableStateOf(false) }
    // The field's last edit took a whole link at once, as a paste does: only then may the clipboard still hold
    // it. Typing, over a paste too, never reads the clipboard, where Android tells the person that Ovenlight did.
    var pastedIn by remember { mutableStateOf(false) }
    // An invite that parsed is the guest's key: it doesn't stay on the clipboard for other apps or paired devices to read.
    val use = { value: String, mayBeCopied: Boolean ->
        try {
            found(InviteLink.parse(value))
            if (mayBeCopied) clearClipboard(context, value)
            true
        } catch (e: InviteLink.ParseError) {
            error = e.message
            false
        }
    }
    Column(
        Modifier.widthIn(max = 640.dp).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(ConnectionCopy.invitePrompt, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
        // The clipboard is read only on a tap, and Android says when it is.
        val nothingToPaste = stringResource(R.string.join_nothing_to_paste)
        FilledTonalButton(
            onClick = { clipboardText(context).let { if (it.isBlank()) error = nothingToPaste else use(it, true) } },
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        ) {
            Icon(painterResource(R.drawable.ic_content_paste), contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.join_paste), style = MaterialTheme.typography.titleMedium)
        }
        // The two quick paths, as equals, before typing.
        if (canScan) {
            FilledTonalButton(
                onClick = {
                    // Turned off for good, the scanner says so, with the way to Settings.
                    RuntimePermissions.request(context, listOf(Manifest.permission.CAMERA), refusedForGood = { scanning = true }) { granted ->
                        if (granted) scanning = true
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) {
                Icon(painterResource(R.drawable.ic_qr_code_scanner), contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.join_scan), style = MaterialTheme.typography.titleMedium)
            }
        }
        Text(
            stringResource(R.string.join_type_it), style = MaterialTheme.typography.titleSmall, color = colors.primary,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp).semantics { heading() },
        )
        val monospace = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
        Column {
            OutlinedTextField(
                text,
                label = { Text(stringResource(R.string.invite_link)) },
                placeholder = { Text("https://ovenlight.app/join#…", style = monospace) },
                textStyle = monospace,
                // A cursor move changes no text, and leaves the last edit as it was.
                // The longest run put in at once, so a paste over a selection of about its length still counts. A new link has no warning yet.
                inputTransformation = InputTransformation {
                    if (!asCharSequence().contentEquals(originalText)) {
                        pastedIn = (0 until changes.changeCount).any { changes.getRange(it).length >= PASTED_AT_ONCE }
                        error = null
                    }
                },
                lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 4),
                isError = error != null,
                supportingText = error?.let { message -> { FieldWarning(message) } },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go,
                ),
                onKeyboardAction = { use(text.text.toString(), pastedIn) },
                modifier = Modifier.fillMaxWidth(),
            )
            TextButton(onClick = { use(text.text.toString(), pastedIn) }, enabled = text.text.isNotBlank(), modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(R.string.join_continue))
            }
        }
    }
    if (scanning) {
        val haptics = LocalHapticFeedback.current
        InviteScannerView(found = {
            scanning = false
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            use(it, false)
        }, cancel = { scanning = false })
    }
}

/** A field that grows by this many characters at once was pasted into, not typed in. */
private const val PASTED_AT_ONCE = 16

/** What's on the clipboard as plain text, or nothing: never a copied file, which reading would open. */
private fun clipboardText(context: Context): String {
    val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip ?: return ""
    return if (clip.itemCount == 0) "" else clip.getItemAt(0).text?.toString().orEmpty()
}

/** Empties the clipboard if it still holds [text], as pasted: a copy the person made since stays. */
internal fun clearClipboard(context: Context, text: String) {
    if (clipboardText(context) == text) context.getSystemService(ClipboardManager::class.java)?.clearPrimaryClip()
}

/** A link that isn't an invite Ovenlight can use, and why. */
@Composable
private fun CantUseInvite(message: String, tryAnother: () -> Unit) = CenteredScroll(contentPadding = 24.dp) {
    Icon(painterResource(R.drawable.ic_error), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(40.dp))
    Text(
        stringResource(R.string.join_cant_use), Modifier.padding(top = 16.dp).semantics { heading() },
        style = OvenType.displayTitle, textAlign = TextAlign.Center,
    )
    Text(
        message, Modifier.padding(top = 8.dp),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
    )
    Button(onClick = tryAnother, modifier = Modifier.padding(top = 24.dp).widthIn(max = 440.dp).fillMaxWidth().heightIn(min = 56.dp)) {
        Text(stringResource(R.string.join_try_another), style = MaterialTheme.typography.titleMedium)
    }
}

/** "Join Riley's Echo Board?", then its progress and how it ended (JoinInviteView). */
@Composable
private fun JoinInvite(invite: InviteLink, state: JoinState, close: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    // Joined, but the app went since (removed, or its access ended): the invite asks again.
    val phase = state.phases[JoinKey(invite)]?.takeUnless { it is JoinPhase.Joined && state.apps.none { app -> app.id == it.app } }
    // Any app can send the link, so while the question asks, an overlay can't tap Join.
    if (phase == null || phase is JoinPhase.NameTaken) GuardedFromOverlays()
    val guard = rememberOverlayGuard(invite)
    val preflight = state.preflight(invite)
    // The invited app once it's on this phone, joined now or before. Its icon can't be fetched
    // until joining gives this phone access to its computer; adding the app fetches it, so the
    // letter turns into the real icon a moment after joining.
    val added = (phase as? JoinPhase.Joined)?.let { joined -> state.apps.firstOrNull { it.id == joined.app } }
        ?: (preflight as? Preflight.AlreadyAdded)?.app
    val preview = remember(invite) { WebApp(name = invite.name, startURL = invite.appURL) }
    // The app this invite's starter copy added, which opens while the claim waits for the computer.
    val starter = state.starterApp(invite)
    val image = added?.let { rememberIcon(it, state.iconRevisions[it.id] ?: 0, state.icon) }
    // The name typed for a group invite, which starts as the one this phone has with its owner.
    val name = rememberSaveable(JoinKey(invite), saver = TextFieldState.Saver) {
        TextFieldState(if (invite.isGroup) state.knownName(invite).orEmpty() else "")
    }
    val typed = InviteLink.guestName(name.text.toString())
    // The taken name, while the field still holds it, as the connector compares names.
    val taken = phase?.taken(typed)
    val join = {
        when {
            invite.isGroup && (typed == null || taken != null) -> Unit
            phase is JoinPhase.NameTaken && typed != null -> state.rename(invite, typed)
            else -> state.accept(invite, if (invite.isGroup) typed else null)
        }
    }
    val asksName = invite.isGroup && (phase is JoinPhase.NameTaken || (phase == null && preflight !is Preflight.AlreadyAdded && preflight !is Preflight.Refused))
    val haptics = LocalHapticFeedback.current
    // Only for a change while the screen shows, not for how the join already stood.
    var felt by remember { mutableStateOf(phase) }
    LaunchedEffect(phase) {
        if (phase != felt) {
            when (phase) {
                is JoinPhase.Joined -> {
                    haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                    // The join landed while the screen shows: the app opens, which closes the screen.
                    added?.let(state.open)
                }
                is JoinPhase.Failed -> haptics.performHapticFeedback(HapticFeedbackType.Reject)
                else -> Unit
            }
        }
        felt = phase
    }

    // Joining a computer that isn't Tailscale's says so, right above Join.
    val warns = phase == null && preflight !is Preflight.AlreadyAdded && preflight !is Preflight.Refused && !invite.usesTailscaleControl
    val scroll = rememberScrollState()
    // When it all doesn't fit, it sits scrolled to the end, so the warning shows beside Join,
    // again after anything changes its height (a rotation, the font size).
    LaunchedEffect(warns) { if (warns) snapshotFlow { scroll.maxValue }.collect { scroll.scrollTo(it) } }

    // The keyboard is up: on a phone on its side the actions go into what scrolls, so the name field keeps the room.
    @OptIn(ExperimentalLayoutApi::class)
    val imeVisible = WindowInsets.isImeVisible
    // Once the invite's key registered this phone, withdrawing may spend a single-use invite, so
    // Stop joining asks first, as Leave does. Before then the invite still works, so it withdraws at once.
    var asksToStop by rememberSaveable(JoinKey(invite)) { mutableStateOf(false) }
    val stop: () -> Unit = { if (state.registered(invite)) { asksToStop = true } else { state.cancel(invite, close) } }
    if (asksToStop) {
        Confirmation(
            ConnectionCopy.stopJoiningTitle(invite.name), ConnectionCopy.stopJoiningDetail(invite.owner), stringResource(R.string.join_stop),
            onDismiss = { asksToStop = false }, cancel = stringResource(R.string.join_keep_waiting), action = { state.cancel(invite, close) },
        )
    }
    val actions: @Composable () -> Unit = {
        Column(Modifier.padding(bottom = 12.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            guard.Reason()
            @Composable
            fun primary(label: String, enabled: Boolean = true, joins: Boolean = false, action: () -> Unit) = Button(
                // Below Android 12 the guard can't hide overlays, so a tap through one doesn't join.
                onClick = if (joins) guard.tap(action) else action, enabled = enabled,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).then(if (joins) guard.modifier else Modifier),
            ) {
                Text(label, style = MaterialTheme.typography.titleMedium)
            }

            val open = stringResource(R.string.join_open, invite.name)
            when {
                phase is JoinPhase.Joined -> primary(stringResource(R.string.join_open, added?.name ?: invite.name)) { added?.let(state.open) ?: close() }
                phase == null && preflight is Preflight.AlreadyAdded -> {
                    primary(stringResource(R.string.join_open, preflight.app.name)) { state.open(preflight.app) }
                    // A new invite after the owner removed the app must reach its connector. A
                    // group link names the person, as this phone's claim answered or whoami says.
                    TextButton(
                        onClick = guard.tap { state.accept(invite, if (invite.isGroup) state.knownName(invite) else null) }, modifier = guard.modifier,
                    ) { Text(stringResource(R.string.join_again)) }
                }
                phase is JoinPhase.Failed && phase.error.isRetryable -> {
                    if (starter != null) {
                        primary(open) { state.open(starter) }
                        TextButton(onClick = { state.retry(invite) }) { Text(stringResource(R.string.try_again)) }
                    } else {
                        primary(stringResource(R.string.try_again)) { state.retry(invite) }
                    }
                    TextButton(onClick = stop, colors = ButtonDefaults.textButtonColors(contentColor = colors.error)) {
                        Text(stringResource(R.string.join_stop))
                    }
                }
                phase is JoinPhase.NameTaken -> {
                    primary(stringResource(R.string.join_join), enabled = typed != null && taken == null, joins = true, action = join)
                    TextButton(onClick = stop, colors = ButtonDefaults.textButtonColors(contentColor = colors.error)) {
                        Text(stringResource(R.string.join_stop))
                    }
                }
                phase is JoinPhase.Failed || (phase == null && preflight is Preflight.Refused) -> primary(stringResource(R.string.join_done), action = close)
                phase != null -> if (starter != null) primary(open) { state.open(starter) }
                else -> {
                    primary(stringResource(R.string.join_join), enabled = !invite.isGroup || typed != null, joins = true, action = join)
                    TextButton(onClick = close) { Text(stringResource(R.string.not_now)) }
                }
            }
        }
    }

    // The actions stay at the bottom; what's above them sits just over them rather than floating
    // mid-screen, and scrolls when it doesn't fit (the largest font sizes, a phone on its side).
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        // At a compact height the icon gives way, so the question still shows above the actions.
        val compact = maxHeight < 480.dp
        Column(Modifier.widthIn(max = 640.dp).fillMaxSize().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            BoxWithConstraints(Modifier.weight(1f)) {
                Column(
                    Modifier.verticalScroll(scroll).heightIn(min = maxHeight).fillMaxWidth().animateContentSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Bottom,
                ) {
                    Spacer(Modifier.height(24.dp))
                    if (!compact) Box(Modifier.padding(bottom = 24.dp)) {
                        AppIconView(added ?: preview, image = image, size = 88.dp)
                        // Named in full: the column's own AnimatedVisibility is in scope too.
                        androidx.compose.animation.AnimatedVisibility(
                            phase is JoinPhase.Joined, Modifier.align(Alignment.BottomEnd).offset(8.dp, 8.dp),
                            enter = scaleIn() + fadeIn(), exit = scaleOut() + fadeOut(),
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_check_circle), contentDescription = null, tint = LocalOvenColors.current.success,
                                modifier = Modifier.size(28.dp).background(LocalOvenColors.current.groupedBackground, CircleShape),
                            )
                        }
                    }
                    // Announced as the join goes along.
                    Column(
                        Modifier.padding(bottom = 24.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        @Composable
                        fun title(text: String) = Text(text, Modifier.semantics { heading() }, style = OvenType.displayTitle, color = colors.onSurface, textAlign = TextAlign.Center)

                        @Composable
                        fun detail(text: String, modifier: Modifier = Modifier) =
                            Text(text, modifier, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)

                        when {
                            phase is JoinPhase.Joined || (phase == null && preflight is Preflight.AlreadyAdded) -> {
                                // The app's own names, which its owner's computer gave, not the link's.
                                title(ConnectionCopy.joined(added?.name ?: invite.name))
                                detail(ConnectionCopy.joinedDetail(added?.sharedBy ?: invite.owner, state.knownName(invite)))
                            }
                            phase is JoinPhase.NameTaken -> {
                                title(ConnectionCopy.nameTakenTitle)
                                detail(ConnectionCopy.nameTaken(phase.name))
                            }
                            phase is JoinPhase.Failed -> {
                                title(phase.error.title(invite.owner, invite.name))
                                detail(
                                    // The copy's line waits for the computer, where a locked-out phone waits to be signed.
                                    if (phase.error == JoinError.Network && starter != null) {
                                        ConnectionCopy.starterReady(invite.owner, invite.name)
                                    } else {
                                        phase.error.message(invite.owner, invite.name)
                                    },
                                )
                            }
                            phase != null -> {
                                // An app already here, joined again, by its own names.
                                title(ConnectionCopy.joining(added?.sharedBy ?: invite.owner, added?.name ?: invite.name))
                                detail(ConnectionCopy.joiningDetail)
                                CircularProgressIndicator(Modifier.padding(top = 8.dp))
                            }
                            preflight is Preflight.Refused -> {
                                title(preflight.error.title(invite.owner, invite.name))
                                detail(preflight.error.message(invite.owner, invite.name))
                            }
                            else -> {
                                // A trial holder's invite has no `to` and isn't a group's; any other trial invite is a friend's.
                                val holder = invite.isTrial && invite.to.isEmpty() && !invite.isGroup
                                title(if (holder) TrialWords.joinTitle else ConnectionCopy.joinTitle(invite.owner, invite.name))
                                // The address reads as code to a friend; TalkBack still says it.
                                val text = when {
                                    holder -> TrialWords.joinDetail
                                    invite.isTrial -> TrialWords.friendDetail(invite.owner, invite.name)
                                    invite.isGroup -> ConnectionCopy.groupJoinDetail(invite.owner, invite.name)
                                    else -> ConnectionCopy.joinDetail(invite.owner, invite.name, invite.to)
                                }
                                val borrowed = state.borrowsAName(invite)
                                val spoken = if (borrowed) text else "$text ${ConnectionCopy.appAddress(invite.host)}"
                                detail(text, Modifier.semantics { contentDescription = spoken })
                                // The link's names are its sender's words: one that borrows a known owner's
                                // shows where it comes from, the address with it, read once.
                                if (borrowed) {
                                    Text(
                                        ConnectionCopy.otherNetwork(invite.owner, invite.host), Modifier.padding(top = 4.dp),
                                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        }
                    }
                    if (asksName) {
                        val problem = taken?.let(ConnectionCopy::nameTakenField) ?: ConnectionCopy.nameProblem(name.text.toString())
                        OutlinedTextField(
                            name,
                            label = { Text(ConnectionCopy.yourName) },
                            lineLimits = TextFieldLineLimits.SingleLine,
                            isError = problem != null,
                            // Why Join waits.
                            supportingText = problem?.let { message -> { FieldWarning(message) } },
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, autoCorrectEnabled = false, imeAction = ImeAction.Go),
                            onKeyboardAction = { join() },
                            modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
                        )
                    }
                    if (warns) {
                        Row(Modifier.padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(painterResource(R.drawable.ic_warning), contentDescription = null, tint = colors.tertiary, modifier = Modifier.size(18.dp))
                            Text(
                                ConnectionCopy.privateServer(invite.control.bareHost.orEmpty(), invite.owner),
                                style = MaterialTheme.typography.bodySmall, color = colors.tertiary,
                            )
                        }
                    }
                    if (imeVisible) actions()
                }
            }
            if (!imeVisible) actions()
        }
    }
}

/**
 * Scans an invite's QR code with the camera, full screen (InviteScannerView). Only an invite
 * link counts. With the camera turned off for Ovenlight for good, or none that opens, it says
 * so, with the way to Settings, and starts once the camera is allowed there.
 */
@Composable
internal fun InviteScannerView(found: (String) -> Unit, cancel: () -> Unit) {
    Dialog(onDismissRequest = cancel, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        // Light icons on the camera's black, in light mode too.
        FullScreenDialogBars(dark = true)
        val context = LocalContext.current
        val allowed = { ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED }
        var permitted by remember { mutableStateOf(allowed()) }
        // No camera to use, or one that wouldn't open.
        var unavailable by remember { mutableStateOf(false) }
        LifecycleResumeEffect(Unit) {
            permitted = allowed()
            onPauseOrDispose {}
        }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            if (permitted && !unavailable) {
                CameraScanner(found, unavailable = { unavailable = true })
                // A shade under the status bar, so its light icons read over a bright scene.
                val shade = Color.Black.copy(alpha = 0.6f)
                Column(Modifier.fillMaxWidth()) {
                    Box(Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars).background(shade))
                    Box(Modifier.fillMaxWidth().height(16.dp).background(Brush.verticalGradient(listOf(shade, Color.Transparent))))
                }
            } else {
                Column(
                    Modifier.align(Alignment.Center).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    Text(stringResource(R.string.join_camera_denied), color = Color.White, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
                    Button(onClick = { RuntimePermissions.openSettings(context) }) { Text(stringResource(R.string.open_settings)) }
                }
            }
            Row(
                Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth()
                    .clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.9f)).padding(start = 18.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.join_point_at_code), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                TextButton(onClick = cancel) { Text(stringResource(R.string.cancel)) }
            }
        }
    }
}

/**
 * The camera's picture, read for an invite code until one is found. The back camera, or the
 * front one where there's no other; with neither, or one that won't open, [unavailable].
 */
@Composable
private fun CameraScanner(found: (String) -> Unit, unavailable: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    val currentFound by rememberUpdatedState(found)
    var picture by remember { mutableStateOf<SurfaceRequest?>(null) }
    LaunchedEffect(lifecycle) {
        val provider = try {
            ProcessCameraProvider.awaitInstance(context)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@LaunchedEffect unavailable()
        }
        val camera = listOf(CameraSelector.DEFAULT_BACK_CAMERA, CameraSelector.DEFAULT_FRONT_CAMERA)
            .firstOrNull { runCatching { provider.hasCamera(it) }.getOrDefault(false) } ?: return@LaunchedEffect unavailable()
        val preview = Preview.Builder().build().also { it.setSurfaceProvider { request -> picture = request } }
        val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
        val frames = Executors.newSingleThreadExecutor()
        val main = ContextCompat.getMainExecutor(context)
        val done = AtomicBoolean(false)
        analysis.setAnalyzer(frames) { image ->
            val link = image.use(InviteScanner::read)
            if (link != null && done.compareAndSet(false, true)) main.execute { currentFound(link) }
        }
        try {
            provider.bindToLifecycle(lifecycle, camera, preview, analysis)
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            unavailable()
        } finally {
            provider.unbind(preview, analysis)
            frames.shutdown()
        }
    }
    picture?.let { CameraXViewfinder(it, Modifier.fillMaxSize()) }
}

/** Reads invite codes from the camera's frames with ZXing's QR reader (decision 6: nothing from Play services). */
object InviteScanner {
    private val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE), DecodeHintType.TRY_HARDER to true)

    /** The invite link in a camera frame, read from its brightness. */
    fun read(image: ImageProxy): String? {
        val plane = image.planes[0]
        val bytes = ByteArray(plane.buffer.remaining()).also { plane.buffer.get(it) }
        return invite(bytes, plane.rowStride, image.width, image.height)
    }

    /** The text of a QR code in [luminance] (a byte a pixel, rows [rowStride] bytes apart) when it's an invite link, else null. */
    fun invite(luminance: ByteArray, rowStride: Int, width: Int, height: Int): String? {
        val source = PlanarYUVLuminanceSource(luminance, rowStride, height, 0, 0, width, height, false)
        val text = try {
            QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), hints).text
        } catch (_: Exception) {
            // Not only ReaderException: anything thrown on the camera's thread would end the app.
            return null
        }
        return text.takeIf { uri(it)?.let(InviteLink::isInvite) == true }
    }
}

/** The launcher's first screen, before any app: anyone may see it, so it names no network. */
object LauncherWelcome {
    const val title = "Welcome to Ovenlight"
    /** Over Join with invite: whose button it is. */
    const val inviteLeadIn = "Got an invite?"
    /** Over Connect my computer, as above. */
    const val ownerLeadIn = "Make your own apps?"
    const val connect = "Connect my computer"
    /** Under Connect my computer, for someone who hasn't set the computer up: [setUpLeadIn], then [setUpLink], which opens Set up my computer. */
    const val setUpLeadIn = "Not set up yet? "
    const val setUpLink = "Here’s how"
    /** What TalkBack reads for the whole line, starting with [setUpLink] so Voice Access finds it by the words it shows. */
    const val setUpSpoken = "Here’s how to set up your computer"
    /** The launcher's own way to the same screen. */
    const val setUp = "Set up my computer"

    // Connect my computer's sign-in, on the welcome and in Set up my computer's second step
    const val starting = "Opening Tailscale…"
    const val slow = "This can take a moment on a slow connection."
    const val failed = "Couldn’t reach Tailscale. Check your connection."
}

/** What Connect my computer, or Set up my computer's Sign in, shows as its sign-in goes ([NodeManager.signIn]). */
enum class SignInButton {
    /** [Offline] is the phone offline while the attempt still works: the button keeps working, since a tap would start nothing, and the failure's line says why. Try again waits for [Failed]. */
    Idle, Starting, Slow, Offline, Failed;

    val busy: Boolean get() = this == Starting || this == Slow || this == Offline

    /** Under the button: it's slow, or what failed. */
    val line: String? get() = when (this) {
        Slow -> LauncherWelcome.slow
        Offline, Failed -> LauncherWelcome.failed
        Idle, Starting -> null
    }

    /** The line is said as a problem. */
    val problem: Boolean get() = this == Offline || this == Failed

    companion object {
        /** With the page open it goes on starting. Back from the page, it's idle again. */
        fun of(stage: NodeManager.SignInStage, phoneOffline: Boolean): SignInButton = when {
            stage == NodeManager.SignInStage.None || stage == NodeManager.SignInStage.Closing -> Idle
            stage == NodeManager.SignInStage.Failed -> Failed
            phoneOffline -> Offline
            stage == NodeManager.SignInStage.Slow -> Slow
            else -> Starting
        }

        /** Busy, it says Tailscale is opening, or once Tailscale's page has closed on a sign-in it took ([NodeState.landed]), connecting, as any node does. */
        fun busyWords(landed: Boolean): String = if (landed) ConnectionCopy.connecting else LauncherWelcome.starting
    }
}

/**
 * The sign-in button: a light haptic on the tap, then a spinner and its [SignInButton.busyWords]
 * at the same size, which can't be tapped again, then Try again once it fails.
 */
@Composable
internal fun SignInButtonView(
    label: String, button: SignInButton, signIn: () -> Unit, modifier: Modifier = Modifier, textStyle: TextStyle = LocalTextStyle.current, landed: Boolean = false,
) {
    val haptics = LocalHapticFeedback.current
    val tonal = ButtonDefaults.filledTonalButtonColors()
    FilledTonalButton(
        // Disabled alone still lets an accessibility service's click through.
        onClick = {
            if (!button.busy) {
                haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                signIn()
            }
        },
        modifier, enabled = !button.busy,
        // Waiting, it looks as it did: only the spinner says it's busy.
        colors = tonal.copy(disabledContainerColor = tonal.containerColor, disabledContentColor = tonal.contentColor),
    ) {
        if (button.busy) {
            CircularProgressIndicator(Modifier.size(18.dp).clearAndSetSemantics {}, color = LocalContentColor.current, strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
        }
        val text = when (button) {
            SignInButton.Idle -> label
            SignInButton.Starting, SignInButton.Slow, SignInButton.Offline -> SignInButton.busyWords(landed)
            SignInButton.Failed -> stringResource(R.string.try_again)
        }
        Text(text, style = textStyle, textAlign = TextAlign.Center)
    }
}

/** Under the sign-in button: it's slow, or what failed. Said as it changes. */
@Composable
internal fun SignInLine(button: SignInButton, modifier: Modifier = Modifier, color: Color = Color.Unspecified, textAlign: TextAlign? = null) {
    val line = button.line ?: return
    Text(line, modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall, color = color, textAlign = textAlign)
}

/**
 * The launcher before anything is set up. Nothing here assumes the person runs their own
 * computers: a friend who got an invite starts here too, and never sees a sign-in. Two groups,
 * each a lead-in over its button, far enough apart to read as two; the owner's has the way to
 * set the computer up under it. The block sits a little below the middle, and scrolls only when
 * the largest font sizes don't fit.
 */
@Composable
fun LauncherWelcome(
    join: () -> Unit, signIn: () -> Unit, cancel: () -> Unit, button: SignInButton, setUp: () -> Unit, modifier: Modifier = Modifier, landed: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    // The words on the lamp's light, as the iPhone's overLight: onSurface in dark, for 4.5:1 on the light.
    val overLight = if (isSystemInDarkTheme()) colors.onSurface else colors.onSurfaceVariant
    val link = LocalOvenColors.current.overLightLink
    BoxWithConstraints(modifier.fillMaxSize()) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).heightIn(min = maxHeight).fillMaxWidth().padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 1.08 to 1 above and below, as on iPhone, so the block's middle sits a little below the middle.
            Spacer(Modifier.weight(1.08f).heightIn(min = 24.dp))
            val wide = Modifier.widthIn(max = 440.dp).fillMaxWidth()
            val leadIn = MaterialTheme.typography.bodyMedium
            Text(LauncherWelcome.title, Modifier.semantics { heading() }, style = OvenType.displayTitle, color = colors.onSurface, textAlign = TextAlign.Center)
            Spacer(Modifier.height(32.dp))
            Text(LauncherWelcome.inviteLeadIn, style = leadIn, color = overLight, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            Button(onClick = join, modifier = wide.heightIn(min = 56.dp)) {
                Text(ConnectionCopy.joinWithInvite, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(40.dp))
            Text(LauncherWelcome.ownerLeadIn, style = leadIn, color = overLight, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            SignInButtonView(LauncherWelcome.connect, button, signIn, wide.heightIn(min = 56.dp), MaterialTheme.typography.titleMedium, landed)
            // The slow or failure line's slot, kept while empty so the block never jumps when it shows.
            val line = with(LocalDensity.current) { MaterialTheme.typography.bodySmall.lineHeight.toDp() }
            Row(Modifier.padding(top = 8.dp).heightIn(min = line), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (button.problem) Icon(painterResource(R.drawable.ic_error), contentDescription = null, Modifier.size(16.dp), tint = colors.error)
                SignInLine(button, Modifier.weight(1f, fill = false), overLight, TextAlign.Center)
            }
            Spacer(Modifier.height(12.dp))
            // Where the link line was, Cancel, while the sign-in waits.
            if (button == SignInButton.Idle) {
                TextButton(onClick = setUp, Modifier.heightIn(min = 48.dp).semantics { contentDescription = LauncherWelcome.setUpSpoken }) {
                    Text(
                        buildAnnotatedString {
                            withStyle(SpanStyle(color = overLight)) { append(LauncherWelcome.setUpLeadIn) }
                            withStyle(SpanStyle(color = link, fontWeight = FontWeight.SemiBold)) { append(LauncherWelcome.setUpLink) }
                        },
                        Modifier.clearAndSetSemantics {}, style = leadIn, textAlign = TextAlign.Center,
                    )
                }
            } else {
                TextButton(onClick = cancel, Modifier.heightIn(min = 48.dp), colors = ButtonDefaults.textButtonColors(contentColor = link)) {
                    Text(stringResource(R.string.cancel), style = leadIn)
                }
            }
            Spacer(Modifier.weight(1f).heightIn(min = 24.dp))
        }
    }
}

/** Above the apps: invites still joining, or stopped by a failure. Tapping one reopens it in the join screen. */
@Composable
fun PendingInvitesBanner(
    invites: List<InviteLink>, phases: Map<JoinKey, JoinPhase>, open: (InviteLink) -> Unit, modifier: Modifier = Modifier,
    held: (InviteLink) -> WebApp? = { null },
) {
    if (invites.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    Column(modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (invite in invites.distinctBy { JoinKey(it) }) {
            key(JoinKey(invite)) {
                val phase = phases[JoinKey(invite)]
                val stopped = phase?.stopReason(invite.owner, invite.name)
                // An app already here, invited to again, waits for its computer under its own names, as its join screen shows it.
                val here = held(invite)
                val preview = remember(invite.invite) { WebApp(name = invite.name, startURL = invite.appURL) }
                val app = here ?: preview
                Surface(onClick = { open(invite) }, shape = RoundedCornerShape(16.dp), color = cardColor, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        AppIconView(app, image = null, size = 36.dp)
                        Column(Modifier.weight(1f)) {
                            Text(app.name, style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
                            // TalkBack says why it stopped as that shows. A name taken is said by its alert.
                            Text(
                                stopped ?: ConnectionCopy.joining(here?.sharedBy ?: invite.owner, app.name),
                                Modifier.semantics { if (phase is JoinPhase.Failed) liveRegion = LiveRegionMode.Polite },
                                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                            )
                        }
                        if (stopped != null) {
                            Icon(painterResource(R.drawable.ic_error), contentDescription = null, tint = colors.tertiary)
                        } else {
                            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                        }
                    }
                }
            }
        }
    }
}
