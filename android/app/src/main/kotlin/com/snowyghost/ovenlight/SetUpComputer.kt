package com.snowyghost.ovenlight

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.net.URI
import kotlinx.coroutines.launch

/** Set up my computer's words, and the handoff's, in Android's sentence case (SetUpComputerSheet on iPhone). */
object SetUpComputer {
    const val title = "Set up your computer"
    const val intro = "Your apps run on your own computer, and Ovenlight opens them here. On that computer, open:"
    const val openStep = "Open the address on your computer and follow the steps there, with your coding agent or by hand."
    const val signInStep = "Sign in to Tailscale here, with the account your computer uses."
    const val publishStep = "Publish an app on your computer, and it shows up here on its own."
    const val publishWait = "You can close this and leave Ovenlight. If no app shows up, run ovenlight doctor on that computer."
    const val approve = "Approve this phone on Tailscale’s Machines page."
    const val signedIn = "Signed in"

    fun signedIn(account: String) = "Signed in as $account"
    const val done = "Done"

    fun arrived(name: String) = "$name is on your phone"

    fun open(name: String) = "Open $name"

    fun step(number: Int) = "Step $number"

    const val send = "Send to my computer"
    const val copyAddress = "Copy address"
    const val copyCommand = "Copy command"
    const val copied = "Copied"

    fun shareTitle(app: String) = "Share $app"

    fun shareBody(app: String) =
        "Sharing starts on your computer. Run this there. It asks who the app is for and gives you an invite link to send them. After that, you can share $app from here too."

    const val shareFoot =
        "The first time on a computer, it asks for an API access token from Tailscale. Before it changes your Tailscale settings, it shows the change and waits for your yes. Only one computer in your Tailscale network can share apps."

    /** The address's subject, where the share target has one, as an email. */
    const val subject = "Set up Ovenlight"

    /** [text] through the Android Sharesheet, so it can go to that computer. */
    fun send(context: Context, text: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        if (text.startsWith("https://")) send.putExtra(Intent.EXTRA_SUBJECT, subject)
        context.startOrFalse(Intent.createChooser(send, null).leavingOutShare(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/**
 * Something to open or run on a computer, handed across from the phone: the text, large and
 * selectable, then Send to my computer and Copy. An https address shows without its scheme on
 * one line, shrinking rather than breaking inside a word; anything else is a command, in
 * monospace. Below Android 13, a copy says so in [snackbars]; from 13 the system confirms it,
 * and says it to TalkBack, itself. [secondary]: Send steps back to an outlined button, for a
 * screen whose main action is now another.
 */
@Composable
fun ComputerHandoff(text: String, snackbars: SnackbarHostState, secondary: Boolean = false) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val address = text.startsWith("https://")
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SelectionContainer {
            if (address) {
                val style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.SemiBold)
                Text(
                    text.removePrefix("https://"), style = style, maxLines = 1, softWrap = false, textAlign = TextAlign.Center,
                    autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = style.fontSize),
                )
            } else {
                Text(text, style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace), textAlign = TextAlign.Center)
            }
        }
        val send: @Composable RowScope.() -> Unit = {
            Icon(painterResource(R.drawable.ic_share), contentDescription = null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(SetUpComputer.send, style = MaterialTheme.typography.titleMedium)
        }
        val wide = Modifier.fillMaxWidth().heightIn(min = 56.dp)
        if (secondary) {
            FilledTonalButton(onClick = { SetUpComputer.send(context, text) }, wide, content = send)
        } else {
            Button(onClick = { SetUpComputer.send(context, text) }, wide, content = send)
        }
        TextButton(onClick = {
            scope.launch {
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(SetUpComputer.subject, text)))
                if (Build.VERSION.SDK_INT < 33) snackbars.showSnackbar(SetUpComputer.copied)
            }
        }) {
            Icon(painterResource(R.drawable.ic_content_copy), contentDescription = null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(if (address) SetUpComputer.copyAddress else SetUpComputer.copyCommand)
        }
    }
}

/**
 * What Set up my computer's second and third rows show, from owner mode, the owner's node and
 * the apps, all of which Ovenlight keeps already: the screen stores nothing of its own.
 */
sealed interface SetUpStatus {
    /** Owner mode is off: Sign in, as Connect my computer on the welcome screen. */
    data object UseOwnComputers : SetUpStatus

    data class SignIn(val url: URI) : SetUpStatus

    data object Approve : SetUpStatus

    /** Starting, connecting, retrying or failed: the node's summary says which. */
    data object Connecting : SetUpStatus

    /** Signed in, with no app of the owner's found yet. */
    data object Waiting : SetUpStatus

    /**
     * An app found on the owner's computers. It counts once found, so a computer that then stops
     * answering doesn't take the row back while its tile is on the launcher. A sign-in or approval
     * asked for again comes first, since that is the step to take.
     */
    data class Arrived(val app: WebApp) : SetUpStatus

    val signedIn: Boolean get() = this == Waiting || this is Arrived

    companion object {
        fun of(ownerEnabled: Boolean, state: NodeState, apps: List<WebApp>): SetUpStatus {
            if (!ownerEnabled) return UseOwnComputers
            when (state) {
                // With no URL, control took the sign-in: connecting, and past the landed wait, Couldn’t connect with Reconnect.
                is NodeState.NeedsLogin -> state.url?.let { return SignIn(it) }
                NodeState.AwaitingApproval -> return Approve
                else -> Unit
            }
            apps.firstOrNull { !it.isShared && it.discovered }?.let { return Arrived(it) }
            return if (state == NodeState.Ready) Waiting else Connecting
        }
    }
}

/** Set up my computer, from the model. */
@Composable
fun SetUpComputerView(model: AppModel, onClose: () -> Unit) {
    val nodes = model.nodes
    val apps by model.registry.appsFlow.collectAsState()
    val ownerEnabled by nodes.ownerEnabled.collectAsState()
    val ownerState by nodes.owner.state.collectAsState()
    val ownerStatus by nodes.owner.status.collectAsState()
    val signInStage by nodes.signInStage.collectAsState()
    val online by TailnetCore.online.collectAsState()
    model.pilotLight.purchase.collectAsState().value
    val pilotLightOnHold by model.pilotLight.onHold.collectAsState()
    val scope = model.scope
    SetUpComputerScreen(
        LauncherState(
            apps = apps, ownerEnabled = ownerEnabled, ownerState = ownerState, ownerStatus = ownerStatus, phoneOffline = !online, signInStage = signInStage,
            present = model.router::present, open = model.router::open, retry = { scope.launch { nodes.restart() } },
            signIn = nodes::signIn, cancelSignIn = nodes::cancelSignIn,
            stopOwner = { scope.launch { nodes.disableOwner() } },
            useDifferentAccount = { scope.launch { nodes.useDifferentAccount() } },
            pilotLightRenews = model.pilotLight.renewsHere,
            pilotLightOnHold = pilotLightOnHold,
        ),
        hasNoAccount = nodes.ownerHasNoAccount,
        onClose = onClose,
    )
}

/**
 * From the welcome screen or the owner's empty launcher: where to start on the computer, then
 * what the phone can see of the rest, as three steps. Close always goes back. Before a sign-in
 * ([hasNoAccount], as Settings decides), with none under way or once Tailscale's page has closed on
 * one, Stop using my own computers at the foot takes owner mode back, without opening Join. A signed-in owner can use a different account,
 * or sign out in Settings, each of which confirms when found apps would go.
 */
@Composable
fun SetUpComputerScreen(state: LauncherState, hasNoAccount: Boolean = false, onClose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val status = SetUpStatus.of(state.ownerEnabled, state.ownerState, state.apps)
    val arrived = (status as? SetUpStatus.Arrived)?.app
    var stopping by remember { mutableStateOf(false) }
    var switching by remember { mutableStateOf(false) }
    val button = SignInButton.of(state.signInStage, state.phoneOffline)
    // Once an app arrives, Open it is the screen's one action, pinned below while the steps scroll.
    val open: (@Composable ColumnScope.() -> Unit)? = arrived?.let { app ->
        {
            Button(onClick = { state.open(app) }, Modifier.widthIn(max = 440.dp).fillMaxWidth().heightIn(min = 56.dp)) {
                Text(SetUpComputer.open(app.name), style = MaterialTheme.typography.titleMedium)
            }
        }
    }
    HandoffScreen(SetUpComputer.title, onClose, bottomBar = open) { snackbars ->
        Text(SetUpComputer.intro, color = colors.onSurfaceVariant)
        // Once an app arrives, Open it is the screen's main action.
        ComputerHandoff(AppLinks.setUp, snackbars, secondary = arrived != null)
        Column {
            // An app can't arrive before the address was opened, so it checks the first step too.
            SetUpStep(1, done = arrived != null, SetUpComputer.openStep)
            SetUpStep(2, done = status.signedIn, SetUpComputer.signInStep) {
                when {
                    // Connect my computer's button, with Cancel beside it while its sign-in waits. Once
                    // Tailscale's page has closed on a sign-in it took, it is connecting, as in Settings.
                    (state.signInPending && !state.ownerState.landed) || status == SetUpStatus.UseOwnComputers || status is SetUpStatus.SignIn -> {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SignInButtonView(stringResource(R.string.app_sign_in), button, state.signIn)
                            if (button != SignInButton.Idle) TextButton(onClick = state.cancelSignIn) { Text(stringResource(R.string.cancel)) }
                        }
                        SignInLine(button)
                    }
                    status == SetUpStatus.Approve -> {
                        Text(SetUpComputer.approve)
                        StepButton(stringResource(R.string.launcher_open_machines)) { state.present(RootSheet.Approve) }
                    }
                    status == SetUpStatus.Connecting -> Text(state.ownerState.summary(lockedOut = state.ownerLockedOut, state.signInPending))
                    else -> {
                        Text(state.ownerStatus?.account?.loginName?.let(SetUpComputer::signedIn) ?: SetUpComputer.signedIn)
                        // Its text starts with the words over it, past the button's own padding.
                        TextButton(onClick = { if (state.hasFoundApps) switching = true else state.useDifferentAccount() }, contentPadding = PaddingValues(horizontal = 0.dp)) {
                            Text(stringResource(R.string.launcher_use_different_account))
                        }
                    }
                }
                // The screen covers the launcher's pill, so it offers Reconnect where Settings does, but
                // not beside a ready node's check, where it reads as a fault, nor once Open is pinned.
                if (state.ownerEnabled && arrived == null && state.ownerState != NodeState.Ready && state.ownerState.offersReconnect(signedIn = !hasNoAccount, state.signInPending)) {
                    StepButton(stringResource(R.string.settings_reconnect), action = state.retry)
                }
            }
            // The row is a polite live region, so TalkBack says the app arriving while the screen
            // shows. Under the lock the screen isn't composed, and one composed with the app already
            // there (after an unlock, a rotation or process death) has nothing to say.
            val arrivesHere = remember { status !is SetUpStatus.Arrived }
            SetUpStep(3, done = arrived != null, arrived?.name?.let(SetUpComputer::arrived) ?: SetUpComputer.publishStep, live = arrivesHere) {
                if (arrived == null) Text(SetUpComputer.publishWait)
            }
        }
        if (hasNoAccount && (!state.signInPending || state.ownerState.landed)) {
            TextButton(onClick = { if (state.hasFoundApps) stopping = true else state.stopOwner() }, Modifier.align(Alignment.CenterHorizontally)) {
                Text(stringResource(R.string.settings_stop_using_my_own_computers))
            }
        }
    }
    if (stopping) {
        // As the Connect card's way back asks, in the words of the button tapped.
        Confirmation(
            stringResource(R.string.settings_stop_using_title), signOutDetail(state.pilotLightRenews, state.pilotLightOnHold),
            stringResource(R.string.settings_stop_using_my_own_computers), onDismiss = { stopping = false }, action = state.stopOwner,
        )
    }
    if (switching) {
        // As the launcher's Use a different account asks.
        Confirmation(
            stringResource(R.string.settings_sign_out_title), signOutDetail(state.pilotLightRenews, state.pilotLightOnHold), stringResource(R.string.settings_sign_out),
            onDismiss = { switching = false }, action = state.useDifferentAccount,
        )
    }
}

/**
 * One step: its number, or a check once the phone sees it done, on its first line, then its words
 * and what they lead to, in a list item's type and colors. TalkBack reads the step, its words and
 * its state as one element, and a button in it on its own.
 */
@Composable
private fun SetUpStep(number: Int, done: Boolean, words: String, live: Boolean = false, below: @Composable ColumnScope.() -> Unit = {}) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            if (done) stateDescription = SetUpComputer.done
            if (live) liveRegion = LiveRegionMode.Polite
        }
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Centered on the words' first line at any text size, so it never floats beside a wrapped step.
        val firstLine = with(LocalDensity.current) { type.bodyLarge.lineHeight.toDp() }
        Box(Modifier.heightIn(min = firstLine), contentAlignment = Alignment.Center) {
            // Read as "Step 2", checked or not: the row's state says done.
            val badge = Modifier.size(28.dp).background(if (done) colors.primary else colors.surfaceContainerHighest, CircleShape)
                .clearAndSetSemantics { text = AnnotatedString(SetUpComputer.step(number)) }
            Box(badge, contentAlignment = Alignment.Center) {
                if (done) {
                    Icon(painterResource(R.drawable.ic_check), contentDescription = null, Modifier.size(18.dp), tint = colors.onPrimary)
                } else {
                    Text("$number", style = type.labelLarge, color = colors.onSurface)
                }
            }
        }
        Column(Modifier.weight(1f)) {
            Text(words, style = type.bodyLarge, color = colors.onSurface)
            CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant, LocalTextStyle provides type.bodyMedium) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), content = below)
            }
        }
    }
}

@Composable
private fun StepButton(label: String, action: () -> Unit) = FilledTonalButton(onClick = action) { Text(label) }

/**
 * Share, for an app that isn't shareable yet: the one command that starts sharing on its
 * computer. Close changes nothing; once the app is shareable, the refresh on coming back to
 * Ovenlight finds it so.
 */
@Composable
fun ShareSetUpScreen(appName: String, slug: String, onClose: () -> Unit) = HandoffScreen(SetUpComputer.shareTitle(appName), onClose) { snackbars ->
    Text(SetUpComputer.shareBody(appName))
    ComputerHandoff(SharingList.shareCommand(slug), snackbars)
    Text(SetUpComputer.shareFoot, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/**
 * Set up my computer's screen, and Share's for an app that isn't shareable: a full screen with a
 * Close icon, as Join's, whose [content] gets the snackbars a copy speaks through below Android 13.
 * The title heads the content rather than the bar, so at any font size it wraps and scrolls. A
 * [bottomBar] is pinned under the scroll ([PinnedBar]), or ends it at the largest text ([pinsBar]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HandoffScreen(
    title: String,
    onClose: () -> Unit,
    bottomBar: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.(SnackbarHostState) -> Unit,
) {
    val background = LocalOvenColors.current.groupedBackground
    val bar = TopAppBarDefaults.pinnedScrollBehavior()
    val snackbars = remember { SnackbarHostState() }
    val scroll = rememberScrollState()
    val pinned = bottomBar.takeIf { pinsBar() }
    Scaffold(
        modifier = Modifier.nestedScroll(bar.nestedScrollConnection).semantics { paneTitle = title },
        containerColor = background,
        snackbarHost = { SnackbarHost(snackbars) },
        bottomBar = {
            if (pinned != null) {
                PinnedBar(scroll, background) {
                    Column(Modifier.padding(start = 24.dp, top = 12.dp, end = 24.dp, bottom = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, content = pinned)
                }
            }
        },
        topBar = {
            TopAppBar(
                title = {},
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
        // With no bar pinned, the words scroll under the navigation bar and end clear of it.
        val edges = if (pinned != null) bars else PaddingValues(top = bars.calculateTopPadding())
        val belowBars = if (pinned != null) Modifier else Modifier.navigationBarsPadding()
        Box(Modifier.fillMaxSize().padding(edges).consumeWindowInsets(edges), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.verticalScroll(scroll).widthIn(max = 640.dp).fillMaxWidth().then(belowBars).padding(horizontal = 24.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Text(title, Modifier.semantics { heading() }, style = OvenType.displayTitle, color = MaterialTheme.colorScheme.onSurface)
                content(snackbars)
                // Unpinned, it ends the scroll, inside the content's own margins.
                if (bottomBar != null && pinned == null) Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, content = bottomBar)
            }
        }
    }
}
