package com.snowyghost.ovenlight

import java.io.File
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.min
import kotlin.math.pow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.Request

/**
 * Where one of Ovenlight's connections is: the owner's own tailnet, or a guest node in someone
 * else's. Drives the launcher's "connecting" state, the login prompt, and when apps may load.
 */
sealed class NodeState {
    data object Idle : NodeState()
    data object Starting : NodeState()
    /**
     * At the sign-in, on Tailscale's page at [url]. Null once that page's URL went with no
     * netmap yet: control took the sign-in, whose key lives only in the node's memory till the
     * netmap, so nothing restarts the node or offers a page then ([NodeManager.signIn] waits on it).
     */
    data class NeedsLogin(val url: URI?) : NodeState()

    /** Registered, waiting for the network's owner to approve this phone. */
    data object AwaitingApproval : NodeState()
    data object Connecting : NodeState()
    data object Ready : NodeState()
    data class Retrying(val attempt: Int) : NodeState()
    data class Failed(val message: String) : NodeState()

    val isBusy: Boolean get() = this == Starting || this == Connecting || this is Retrying

    /**
     * Whether the sign-in page closes: the phone is connected, or the node failed. A tailnet that
     * approves each new device keeps it open through the start between the sign-in and the
     * approval, and the wait for approval, so the owner can carry on in Tailscale's pages. Idle
     * doesn't close it either: that is Ovenlight closing its nodes while away.
     */
    val endsSignIn: Boolean get() = this == Ready || (this is Failed && !isStuck)

    /**
     * A start or stop is past its limit, which says nothing of the login, and may yet end. Only
     * reopening Ovenlight is sure to get past it, so nothing offers to try again.
     */
    val isStuck: Boolean get() = this == Failed(ConnectionCopy.stuck)

    /** The node is down and nothing is bringing it up, so Settings offers to. */
    val isOff: Boolean get() = this == Idle || (this is Failed && !isStuck)

    /**
     * At a sign-in control took, with no netmap yet ([NeedsLogin] with no URL). [signInPending]
     * says whether the landed wait still runs; past its mark it's Couldn't connect, whose Reconnect
     * waits again ([NodeManager.restart]).
     */
    val landed: Boolean get() = this is NeedsLogin && url == null

    /**
     * Whether Settings offers Reconnect: at Off, for a signed-in owner's node that's up or coming
     * up, which can look ready and carry nothing, and for a landed sign-in past its wait. Not on
     * the way in, where a restart would only set the sign-in back, and not stuck (see [isStuck]).
     */
    fun offersReconnect(signedIn: Boolean, signInPending: Boolean = false): Boolean = when {
        landed -> !signInPending
        this == Connecting || this == Ready || this is Retrying -> signedIn
        else -> isOff
    }

    /**
     * What Settings and a problem report call the state. A node Tailnet Lock keeps out runs and
     * reaches nothing, so it isn't called connected ([TailnetStatus.isLockedOut]). A landed
     * sign-in is connecting while its wait runs ([signInPending]), and couldn't connect after.
     */
    fun summary(lockedOut: Boolean, signInPending: Boolean = false): String = when (this) {
        Idle -> "Off"
        Starting, Connecting, is Retrying -> "Connecting"
        is NeedsLogin -> if (url != null) "Not signed in" else if (signInPending) "Connecting" else ConnectionCopy.couldNotConnect
        AwaitingApproval -> "Needs approval"
        Ready -> if (lockedOut) ConnectionCopy.lockedOut else "Connected"
        is Failed -> message
    }

    /**
     * For the log, which is public: the sign-in link is left out, since whoever opens it first
     * can sign the node in to their own account. Written as iOS writes its states.
     */
    val logDescription: String
        get() = when (this) {
            Idle -> "idle"
            Starting -> "starting"
            is NeedsLogin -> "needsLogin"
            AwaitingApproval -> "awaitingApproval"
            Connecting -> "connecting"
            Ready -> "ready"
            is Retrying -> "retrying(attempt: $attempt)"
            // Its message is the summary, which Report a problem shows beside it.
            is Failed -> "failed"
        }
}

/** How long a start or stop holds up its caller, and goes on before the state says it's stuck. */
private const val STEP_LIMIT_MILLIS = 20_000L

/** How long Connect my computer waits for the sign-in page before it says it's slow, and before it gives up. */
const val SIGN_IN_SLOW_MILLIS = 8_000L
const val SIGN_IN_LIMIT_MILLIS = 30_000L

/**
 * Back from a kept-alive sign-in page, the polls that must still read the sign-in before owner
 * mode goes off for the run: one may have started before the return. A sign-in that reaches the
 * node later still turns it on ([NodeManager.signIn]), since the back-out leaves the node running.
 */
const val SIGN_IN_CLOSE_POLLS = 3

/**
 * Inputs to the state machine: lifecycle calls, the node's backend state, and the result of the
 * reachability check that runs once the node is up.
 */
sealed class NodeEvent {
    data object Start : NodeEvent()
    data object Stop : NodeEvent()
    data class Backend(val state: String, val authURL: URI?) : NodeEvent()
    data object Reachable : NodeEvent()
    data object Unreachable : NodeEvent()
    data class Error(val message: String) : NodeEvent()
}

object NodeMachine {
    /**
     * Checks after the node is up before Ovenlight stops waiting and lets apps report their own
     * errors. The first WireGuard handshake after a restart is sometimes lost.
     */
    const val maxRetries = 5

    fun next(state: NodeState, event: NodeEvent): NodeState = when (event) {
        NodeEvent.Start -> NodeState.Starting
        NodeEvent.Stop -> NodeState.Idle
        is NodeEvent.Error -> NodeState.Failed(event.message)
        NodeEvent.Reachable -> when (state) {
            NodeState.Connecting, is NodeState.Retrying, NodeState.Ready -> NodeState.Ready
            else -> state
        }
        NodeEvent.Unreachable -> when (state) {
            NodeState.Connecting -> NodeState.Retrying(1)
            is NodeState.Retrying -> if (state.attempt < maxRetries) NodeState.Retrying(state.attempt + 1) else NodeState.Ready
            else -> state
        }
        is NodeEvent.Backend -> when (event.state) {
            "NeedsLogin" -> when {
                event.authURL != null -> NodeState.NeedsLogin(event.authURL)
                state is NodeState.NeedsLogin -> NodeState.NeedsLogin(null)
                else -> NodeState.Starting
            }
            "NeedsMachineAuth" -> NodeState.AwaitingApproval
            "Running" -> when (state) {
                NodeState.Ready, is NodeState.Retrying, NodeState.Connecting -> state
                else -> NodeState.Connecting
            }
            "Stopped" -> NodeState.Failed(ConnectionCopy.stopped)
            // NoState, Starting
            else -> when (state) {
                is NodeState.NeedsLogin, is NodeState.Failed, NodeState.AwaitingApproval -> NodeState.Connecting
                else -> state
            }
        }
    }
}

/** The parts of the node's status (the Go core's ipnstate.Status JSON) Ovenlight uses. */
@Serializable
data class TailnetStatus(
    @SerialName("BackendState") val backendState: String = "NoState",
    @SerialName("AuthURL") val authURL: String = "",
    @SerialName("Self") val selfNode: Peer? = null,
    @SerialName("Peer") private val peersByKey: Map<String, Peer> = emptyMap(),
    @SerialName("User") val users: Map<String, User> = emptyMap(),
    @SerialName("CurrentTailnet") val tailnet: Tailnet? = null,
    /** The node's health warnings, as Tailscale words them, sorted by [decode]: it lists them in no fixed order, and a poll that changes nothing must be equal. */
    @SerialName("Health") val health: List<String> = emptyList(),
    /**
     * The current profile's saved prefs hold a node key (ipnlocal's hasNodeKeyLocked): a saved
     * login. A fresh one is copied there with the first netmap after control takes it, as the
     * state leaves NeedsLogin, so until then this is false ([signInURLGone] covers that wait).
     */
    @SerialName("HaveNodeKey") val haveNodeKey: Boolean = false,
) {
    @Serializable
    data class Peer(
        @SerialName("HostName") val hostName: String = "",
        @SerialName("DNSName") val dnsName: String = "",
        @SerialName("OS") val os: String = "",
        @SerialName("Online") val online: Boolean = false,
        @SerialName("UserID") val userID: Long = 0,
        /** ACL tags; a tagged node belongs to the tailnet, not to a user. */
        @SerialName("Tags") val tags: List<String> = emptyList(),
        /** Tailscale's stable node ID, which a node made anew under the same name doesn't keep. */
        @SerialName("ID") val id: String = "",
    )

    @Serializable
    data class User(@SerialName("LoginName") val loginName: String, @SerialName("DisplayName") val displayName: String)

    @Serializable
    data class Tailnet(@SerialName("Name") val name: String, @SerialName("MagicDNSSuffix") val magicDNSSuffix: String)

    @Transient
    val peers: List<Peer> = peersByKey.values.toList()

    /** The signed-in account, for Settings. */
    val account: User? get() = selfNode?.let { users[it.userID.toString()] }

    /**
     * The node holds a login: it's past its sign-in, or it has an account or a node key. A key
     * that expired still counts, so nothing that reads this logs out a node a sign-in renews.
     */
    val holdsLogin: Boolean get() = backendState != "NoState" && backendState != "NeedsLogin" || account != null || haveNodeKey

    /**
     * At NeedsLogin with no sign-in URL. A node says so for a moment after its start, before it
     * has one; after a page from it was offered, it's control's yes to the login before the first
     * netmap (ipnlocal resets the URL at LoggedIn and stays at NeedsLogin while the netmap is
     * nil). So only the page's URL going reads it as a login ([NodeManager.watchLanding]).
     */
    val signInURLGone: Boolean get() = backendState == "NeedsLogin" && authURL.isEmpty()

    /**
     * Tailnet Lock keeps this node out until the network's owner signs it: it runs, and nothing
     * answers it. Tailscale's warning ends with its own link, which stays as the words before it
     * change.
     */
    val isLockedOut: Boolean get() = health.any { it.endsWith("https://tailscale.com/s/locked-out") }

    val event: NodeEvent get() = NodeEvent.Backend(backendState, if (authURL.isEmpty()) null else uri(authURL))

    companion object {
        fun decode(json: String): TailnetStatus? = try {
            ovenlightJSON.decodeFromString(serializer(), json).let { it.copy(health = it.health.sorted()) }
        } catch (_: Exception) {
            null
        }
    }
}

/** What a probe of one app through a node found. */
enum class Reach {
    Reached,

    /** The app's connector answered that this device isn't invited (a guest whose access ended, or one that hasn't claimed yet). */
    NotInvited,
    Unreachable,
}

/** One embedded node as the managers see it: the Go core's node, or a fake in tests. Every call blocks. */
interface TailnetNode {
    /** Returns once the backend runs; signing in, or joining with a key, carries on after. */
    fun start()

    /** Waits until Running: tsnet's own error text, "timed out waiting for the node", or "node closed". */
    fun waitUp(timeoutMillis: Long)
    fun statusJSON(): String
    fun loginInteractive()
    fun logout()

    /** Closes it, keeping its state; a closed node never starts again. */
    fun close()
}

/** Sends one request through a node, as a [Fetch] sends a GET: null when no answer came. */
typealias Send = suspend (Request) -> FetchResponse?

/** GETs through this session. */
fun Send.asFetch(): Fetch = { uri -> this(Request.Builder().url(uri.toString()).build()) }

/** What the managers need from the Go core: nodes, and fetches through its proxy. */
interface TailnetClients {
    fun newNode(id: String, directory: File, hostName: String, controlURL: String, authKey: String): TailnetNode

    /** Sends requests through the proxy with a route key (app-<store> or node-<membership>). */
    fun session(routeKey: String, timeoutMillis: Long, totalMillis: Long): Send

    /** A [session] for Keep Warm's copy downloads, whose calls never hold up the others. */
    fun copySession(routeKey: String): Send

    /** The membership is gone: its node- key routes nowhere any more. */
    fun forget(membershipID: String)
}

/**
 * One embedded node, for one membership: the owner's own tailnet, or a guest device in
 * someone else's (no VPN). Pages and Ovenlight's own requests reach it through the core's
 * proxy. Its login state stays in its own folder.
 *
 * Its state belongs to [scope]'s dispatcher (the main thread in the app), and the Go calls,
 * which block, run on [io].
 */
class MembershipNode(
    val id: String,
    /** Null once the membership is gone, so a late start can't bring back a node for it. */
    private val settings: () -> Settings?,
    private val clients: TailnetClients,
    private val stateDirectory: (String) -> File,
    private val preferences: KeyValueStore,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val now: () -> Long,
    private val log: (String) -> Unit,
    /** The owner's node saw its tailnet's MagicDNS suffix. */
    private val rememberOwnerSuffix: (String) -> Unit,
    /** Ovenlight is away (see AppLifecycle): the node idles until it comes back. */
    private val pollingPaused: () -> Boolean,
    /** Runs as the node starts to log out, so the web views it carried go first, and again at its end, for any made meanwhile. */
    private val loggingOut: (MembershipNode) -> Unit,
    /** Whether the phone could hear an app's answer now (see [NodeManager.canHear]). */
    private val canHear: () -> Boolean,
) {
    data class Settings(
        val controlURL: String,
        /** Registers a node that has no login yet: a debug key for the owner, the invite's key for a guest that hasn't joined. */
        val authKey: String?,
        val hostName: String,
    )

    val isOwner: Boolean get() = id == Membership.ownerID

    private val mutableState = MutableStateFlow<NodeState>(NodeState.Idle)
    val state: StateFlow<NodeState> = mutableState
    private val mutableStatus = MutableStateFlow<TailnetStatus?>(null)
    val status: StateFlow<TailnetStatus?> = mutableStatus

    /** See [TailnetStatus.isLockedOut], as the last poll read it. A stop clears it with the status. */
    val isLockedOut: Boolean get() = status.value?.isLockedOut == true

    /** Apps found on the tailnet in the last reachability check (owner only). */
    private val mutableDiscovered = MutableStateFlow<List<DiscoveredApp>>(emptyList())
    val discovered: StateFlow<List<DiscoveredApp>> = mutableDiscovered

    /** Whether each host answered its last probe; null until the first one. Hosts whose computer is offline aren't probed. */
    private val mutableAnswers = MutableStateFlow<Map<String, Boolean>?>(null)
    val answers: StateFlow<Map<String, Boolean>?> = mutableAnswers

    /**
     * Each host's last word, from a look or an app's check ([canReach]), and when it came, for
     * [missedLately]. A check before the first look counts here, though [answers] stays null.
     * Read and written on [scope]'s dispatcher, as the node's other state.
     */
    private val heard = mutableMapOf<String, Heard>()

    private class Heard(val at: Long, val answered: Boolean)

    /**
     * The hosts that answered since the node last started, at a look, an app's check or a call from
     * a page ([answered]). Try again restarts a ready node its app's host hasn't answered
     * ([restartIfUnheard]), so a host on the public internet here changes nothing.
     */
    private val heardHosts = mutableSetOf<String>()

    /** Whether [host]'s last word, from a look or an app's check, was a miss under [MISSED_LATELY_MILLIS] ago. */
    fun missedLately(host: String): Boolean =
        heard[Discovery.normalizedHost(host)]?.let { !it.answered && now() - it.at < MISSED_LATELY_MILLIS } == true

    /**
     * The node has looked at its computers once ready, whatever came back: [answers] stays null
     * through the retries as it comes up, which reach no computer at one with Tailscale and no
     * connector yet.
     */
    private val mutableLooked = MutableStateFlow(false)
    val looked: StateFlow<Boolean> = mutableLooked

    /** For a guest: the app hosts to probe, its apps and the invites being claimed. */
    var guestHosts: () -> List<String> = { emptyList() }

    /** For a guest: the slug of each of its apps that has one, by normalized host (see [PeerAbsence]). */
    var guestSlugs: () -> Map<String, String> = { emptyMap() }

    /** For the owner: the launcher's apps (see [Discovery.watchedHosts]). */
    var launcherApps: () -> List<WebApp> = { emptyList() }

    /** Runs each time the node's look at its computers has answers, once the look has made the node ready. */
    var onAnswers: () -> Unit = {}

    /** Runs after each look at its computers, with the hosts that answered. */
    var onLooked: (Set<String>) -> Unit = {}

    /** For a guest: hosts whose connector said "not invited" in a probe. */
    var onNotInvited: (Set<String>) -> Unit = {}

    /** For a guest: each app's name as its connector gives it in a probe, by host. */
    var onAppNames: (Map<String, String>) -> Unit = {}

    /** For a guest: the name the app hosts that answered call this phone's person now. */
    var onGuestName: (String) -> Unit = {}

    /**
     * For a guest, off the main thread: as each whoami answers, at a look or an opening ([canReach]),
     * an app host that admitted it and the ID of the person it takes this phone for now (see [CopyStore.person]),
     * with that person's name when the same answer gives one.
     */
    var onPersonID: (host: String, id: String, name: String?) -> Unit = { _, _, _ -> }

    /** For a guest: the backend has needed a login for a few polls in a row. */
    var onLoginLost: () -> Unit = {}

    /** For a guest: app hosts gone from the node's peers for a few minutes (see [PeerAbsence]). */
    var onPeersGone: (Set<String>) -> Unit = {}

    /** Runs with each status read, before any look the read leads to (see [NodePins]). */
    var onStatus: suspend (TailnetStatus) -> Unit = {}

    private var node: TailnetNode? = null
    private var cachedFetch: Fetch? = null
    private var pollJob: Job? = null

    /** Each start or stop waits for the one before, so two nodes never share a folder and a stop never races its start. */
    private val lifecycle = Mutex()
    private var probedHosts: List<String>? = null
    private var lastProbe: Long? = null

    /** The next look comes a minute after the last: that one had a host that didn't answer, or something since asked for it ([lookSoon]). */
    private var lastProbeMissed = false

    /**
     * The owner's hosts newly seen that haven't answered yet, each with the looks it has missed,
     * the fewest of which bring the next look sooner ([Discovery.lookAgainAfterMillis]). A guest's
     * looks stay a minute apart, as [GuestSilence] counts them.
     */
    private var newcomers = emptyMap<String, Int>()

    /** Every host this node has looked at. */
    private var seenHosts = emptySet<String>()
    private var loginLostPolls = 0
    private var absence = PeerAbsence()
    private val silence = GuestSilence()
    private val stale = StaleNode()

    /** Ends a poll's wait early ([pollNow]). */
    private val pollWake = Channel<Unit>(Channel.CONFLATED)

    /**
     * A connected node's next poll, now rather than at its 10 seconds, as a pull asks: Tailnet
     * Lock letting the node in shows at once ([TailnetStatus.isLockedOut]). In any other state
     * the node polls every second or faster.
     */
    fun pollNow() {
        if (mutableState.value == NodeState.Ready) pollWake.trySend(Unit)
    }

    /** Bumped on every start and stop so work from an older node can't touch the new one. */
    private var generation = 0
    private val restarting = AtomicBoolean(false)

    /** Set by [forget] until [startAfresh]: its membership is being removed, or a Sign Out runs, so no start brings the node back. */
    private var forgotten = false

    val isRunning: Boolean get() = node != null

    /** The key this node registered with: set by a start with no saved login, which is when tsnet uses one. */
    var registeredWith: String? = null
        private set

    /** The proxy's route key for this node's own requests. */
    private val routeKey: String get() = "node-$id"

    // Lifecycle

    /**
     * Tries again, after a failure or from Reconnect. One at a time, so a second tap adds nothing
     * to a restart under way. Not the owner's during a Sign Out, from its removals on: a mark left
     * by a force quit is finished at launch. Never at a sign-in control took before its netmap
     * ([NodeState.NeedsLogin] with no URL), whose key a restart would drop. True when it ran.
     */
    suspend fun restart(): Boolean {
        if (!claimRestart()) return false
        restartNow()
        return true
    }

    private fun claimRestart(): Boolean {
        val signingOut = id == Membership.ownerID && preferences.getBoolean(NodeManager.SIGN_OUT_PENDING_KEY)
        val landed = state.value.landed
        return !(state.value.isStuck || forgotten || signingOut || landed) && restarting.compareAndSet(false, true)
    }

    /** A restart, once [claimRestart] took it. */
    private suspend fun restartNow() {
        try {
            stop()
            start()
        } finally {
            restarting.set(false)
        }
    }

    /**
     * Try again or Reload on a page ([AppPage.reload], [AppPage.tryCallsAgain]): restarts a ready
     * node that [host], the page's app, hasn't answered since it started, with the phone online.
     * One that came up while its computer slept can keep a path that stays dead after the computer
     * wakes, and only a fresh start clears it. Decided at once, and the node stops before this
     * returns, unless a step before it holds it, so the page's next look waits for the new node.
     * True if it restarts. A second tap during the restart adds nothing.
     */
    fun restartIfUnheard(host: String): Boolean {
        if (mutableState.value != NodeState.Ready || !TailnetCore.online.value || Discovery.normalizedHost(host) in heardHosts || !claimRestart()) return false
        log("$id: Try again restarted the node, which its app's computer hadn't answered since it started")
        scope.launch(start = CoroutineStart.UNDISPATCHED) { restartNow() }
        return true
    }

    /** A call from a page reached [host] through the node (see [heardHosts]). */
    fun answered(host: String) {
        heardHosts += Discovery.normalizedHost(host)
    }

    /**
     * Starts the node unless it is running, after any start or stop under way. Starts and stops
     * finish even when their caller is canceled (a screen leaving, say), as iOS runs each in a
     * task of its own: one cut short would leave a node open in the core that nothing holds.
     * Its caller waits for it for [withinMillis].
     */
    suspend fun start(withinMillis: Long = STEP_LIMIT_MILLIS) = withContext(NonCancellable) {
    inOrder(withinMillis) {
        if (node != null || forgotten) return@inOrder
        val settings = settings() ?: return@inOrder
        generation += 1
        heardHosts.clear()
        send(NodeEvent.Start)
        launch(settings, generation)
    }
    }

    /** Closes the node, keeping its state on disk. Finishes even when its caller is canceled (see [start]). */
    suspend fun stop() = withContext(NonCancellable) {
    generation += 1
    mutableStatus.value = null // so a wait on this node reads the next one's status, not this one's last
    mutableLooked.value = false // the node started again counts once it has looked
    heard.clear()
    heardHosts.clear()
    inOrder(STEP_LIMIT_MILLIS) { close(forget = false) }
    }

    /**
     * Runs a start or stop after the one before. tsnet's close has no time limit, and only a new
     * process can safely replace a node that won't close: while it lingers it can still hold the
     * login's connection and write over the state, so nothing else opens that directory. Later
     * steps keep their place behind it, running if it ever ends. Past [stuckAfterMillis] of the
     * step's own, from when it starts, the state says to reopen Ovenlight until the step ends. Past
     * [withinMillis] from the call the caller goes on (null waits however long it takes), and with
     * [untilStuck] as soon as the state says it's stuck. Both clocks stop while the phone sleeps,
     * as delay does on Main, and count a stretch the cached-app freezer held Ovenlight for as one
     * tick ([tick]). True if the step ended before its caller went on.
     */
    private suspend fun inOrder(
        withinMillis: Long?, stuckAfterMillis: Long = STEP_LIMIT_MILLIS, untilStuck: Boolean = false, work: suspend () -> Unit,
    ): Boolean {
        val step = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycle.withLock {
                val watch = scope.launch {
                    tick(stuckAfterMillis)
                    send(NodeEvent.Error(ConnectionCopy.stuck))
                }
                try {
                    work()
                } finally {
                    watch.cancel()
                    if (state.value.isStuck) send(if (node == null) NodeEvent.Stop else NodeEvent.Start)
                }
            }
        }
        val limit = when {
            untilStuck -> scope.launch { state.first { it.isStuck } }
            withinMillis != null -> scope.launch { tick(withinMillis) }
            else -> null
        }
        if (limit != null) {
            try {
                select {
                    step.onJoin {}
                    limit.onJoin {}
                }
            } finally {
                limit.cancel()
            }
        } else {
            step.join()
        }
        return step.isCompleted
    }

    /**
     * Sleeps for [millis] in half-second sleeps. A frozen process's delays come due all at once
     * when it thaws, with the phone awake all along, so a stretch frozen counts as one of them.
     */
    private suspend fun tick(millis: Long) {
        var waited = 0L
        while (waited < millis) {
            val step = minOf(500L, millis - waited)
            delay(step)
            waited += step
        }
    }

    /** [stop]'s work, in its turn. */
    private suspend fun close(forget: Boolean) {
        pollJob?.cancel()
        pollJob = null
        cachedFetch = null
        send(NodeEvent.Stop)
        node?.let { node ->
            this.node = null
            withContext(io) { runCatching { node.close() }.onFailure { log("$id: close failed: ${it.message}") } }
        }
        if (forget) withContext(io) { stateDirectory(id).deleteRecursively() }
    }

    /** Makes and starts the node, and unless it starts only to log out ([logOutAndForget]), polls it. */
    private suspend fun launch(settings: Settings, current: Int, polls: Boolean = true) {
        val directory = stateDirectory(id).apply { mkdirs() }
        if (withContext(io) { NodeManager.hasNoLogin(directory) }) registeredWith = settings.authKey
        val node = try {
            withContext(io) {
                // The core holds a node from newNode on, so one whose start fails is closed, or
                // the membership could never start another.
                val made = clients.newNode(id, directory, settings.hostName, settings.controlURL, settings.authKey.orEmpty())
                try {
                    made.start()
                } catch (e: Exception) {
                    runCatching { made.close() }
                    throw e
                }
                made
            }
        } catch (e: Exception) {
            log("$id: node start failed: ${e.message}")
            send(NodeEvent.Error(ConnectionCopy.couldNotStart))
            return
        }
        // A node made only to log out ([polls] false) is the lock holder's own: a stop that lands
        // meanwhile still closes it, after the logout, and bumping the generation is no reason to close it first.
        if (polls && current != generation) {
            withContext(io) { runCatching { node.close() } }
            return
        }
        this.node = node
        cachedFetch = null
        loginLostPolls = 0
        absence = PeerAbsence()
        stale.reset()
        log("$id: node started")
        if (polls) pollJob = scope.launch { poll(current) }
    }

    /**
     * Waits for the node to register and come up, which a guest's first join needs: the wait
     * reports an invite key the control server refused (used or expired), which the status
     * never says. Null when it came up, else tsnet's text, which JoinError reads.
     */
    suspend fun waitUntilUp(timeoutMillis: Long): String? {
        val node = node ?: return "no node"
        val current = generation
        return try {
            withContext(io) { node.waitUp(timeoutMillis) }
            if (current == generation) null else "node closed"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (current != generation) "node closed" else e.message ?: "no node"
        }
    }

    /**
     * The MagicDNS suffix of the owner's tailnet: from the node's status, or as last seen, so an
     * app opened before the node reports still routes through it. It goes with Sign Out and Stop
     * Using My Own Computers. Null for a guest.
     */
    val magicDNSSuffixSeen: String?
        get() {
            if (!isOwner) return null
            mutableStatus.value?.tailnet?.magicDNSSuffix?.takeIf { it.isNotEmpty() }?.let { return it }
            return preferences.getString(NodeManager.OWNER_SUFFIX_KEY)
        }

    /** For tests: what [readStatus] reads now, with no suspension, in place of the node. Debug builds only: a release leaves it out. */
    internal var testReadsNow: (() -> TailnetStatus?)? = null

    /** The node's status, read from the node now. */
    suspend fun readStatus(): TailnetStatus? {
        if (BuildConfig.DEBUG) testReadsNow?.let { return it() }
        val node = node ?: return null
        return withContext(io) { runCatching { node.statusJSON() }.getOrNull() }?.let(TailnetStatus::decode)
    }

    /** The MagicDNS suffix of the network the node is in, read from the node now. */
    suspend fun magicDNSSuffix(): String? = readStatus()?.tailnet?.magicDNSSuffix

    /**
     * Logs the node out of its network, closes it and deletes its state. A node that isn't
     * running, but has a saved login, starts from it first, so the device doesn't stay listed
     * on the network. A logout that can't finish within its 5 s, as offline, still forgets the state.
     * [untilStuck] waits only until the state says it's stuck, and is false if that came first:
     * the logout goes on.
     */
    suspend fun logOutAndForget(untilStuck: Boolean = false): Boolean = withContext(NonCancellable) {
        // Its next start must not route them again, into whatever network it signs in to.
        loggingOut(this@MembershipNode)
        // After any start under way, so the node it makes is logged out, not closed with its
        // state deleted, and all in one step, so a start that comes meanwhile makes a node of its
        // own once the state is gone. However long a close before it takes: the state stays till then.
        // A start and a close, each given a step's time, and the logout its 5 seconds.
        val stuckAfter = STEP_LIMIT_MILLIS * 2 + 5_000
        inOrder(withinMillis = null, stuckAfterMillis = stuckAfter, untilStuck = untilStuck) {
            if (node == null) {
                settings()?.takeUnless { withContext(io) { NodeManager.hasNoLogin(stateDirectory(id)) } }?.let { settings ->
                    generation += 1
                    launch(settings, generation, polls = false)
                }
            }
            node?.let { node -> withContext(io) { runCatching { node.logout() }.onFailure { log("$id: logout failed: ${it.message}") } } }
            generation += 1
            mutableStatus.value = null
            close(forget = true)
            registeredWith = null
            preferences.remove(onlineReportedKey)
            mutableAnswers.value = null
            heard.clear()
            heardHosts.clear()
            mutableLooked.value = false
            mutableDiscovered.value = emptyList()
            seenHosts = emptySet()
            // A view made since the start, by a tap meanwhile, goes too: none outlives the logout.
            loggingOut(this@MembershipNode)
        }
    }

    /** Logs out and forgets, as its membership goes or a Sign Out runs: no start, even one waiting on the logout, runs until [startAfresh]. */
    suspend fun forget() {
        forgotten = true
        logOutAndForget()
    }

    /** Ends [forget]'s hold, as a Sign Out ends, and starts the node now if [starting]. */
    suspend fun startAfresh(starting: Boolean) {
        forgotten = false
        if (starting) start()
    }

    // Status and reachability

    private suspend fun poll(current: Int) {
        while (current == generation) {
            if (pollingPaused()) {
                delay(1_000)
                continue
            }
            val node = node ?: return
            val status = withContext(io) { runCatching { node.statusJSON() }.getOrNull()?.let(TailnetStatus::decode) }
            if (status != null && current == generation) {
                // Polls repeat while nothing changes; only a change should redraw.
                if (status != mutableStatus.value) {
                    mutableStatus.value = status
                    if (isOwner) status.tailnet?.magicDNSSuffix?.takeIf { it.isNotEmpty() }?.let(rememberOwnerSuffix)
                }
                send(status.event)
                val outOfMapPoll = mutableState.value == NodeState.Ready && status.backendState == "Running" && status.selfNode?.online == false
                // In front, off any excursion, with a network: only then does the node's silence say anything.
                if (stale.polled(outOfMapPoll, canHear = canHear() && !pollingPaused(), now = now())) scope.launch { restartStale() }
                if (stale.needsLook) rediscover()
                onStatus(status)
                if (isOwner) {
                    watchOwnerLogin(status, node)
                } else {
                    watchLogin(status.backendState)
                    watchPeers(status)
                    if (!onlineReported && GuestProbe.reportsOnline(status)) preferences.putBoolean(onlineReportedKey, true)
                }
                val state = mutableState.value
                if (state == NodeState.Connecting || state is NodeState.Retrying) {
                    checkReachability(current)
                    continue
                }
                if (state == NodeState.Ready && Discovery.lookAgain(probeHosts != probedHosts, lastProbe, lastProbeMissed, now(), newcomers.values.minOrNull() ?: 0)) rediscover()
            }
            // Quick while the node comes up, so an app opened on a closed node loads as soon as it
            // can, though not on a phone that can't reach the network; a wait for a login keeps
            // its once a second, which the login watches count in.
            val after = mutableState.value
            val comingUp = (after == NodeState.Starting || after == NodeState.Connecting) && status?.backendState != "NeedsLogin"
            val wait = when {
                after == NodeState.Ready -> 10_000L
                comingUp && canHear() -> 250L
                else -> 1_000L
            }
            withTimeoutOrNull(wait) { pollWake.receive() }
        }
    }

    private fun watchLogin(backend: String) {
        loginLostPolls = if (backend == "NeedsLogin") loginLostPolls + 1 else 0
        if (loginLostPolls == 3) onLoginLost()
    }

    /**
     * tsnet asks for a sign-in page only as the node starts, so an owner node whose key expires
     * while it runs would wait at NeedsLogin with no page. After some polls like that it asks
     * ([asksForSignInPage]), and the page shows up in the status as at first sign-in. Only with a
     * saved key, and never once a page has shown since NeedsLogin began, which the state keeps
     * ([NodeState.NeedsLogin] with no URL): its URL gone then is control's yes before the first netmap
     * ([TailnetStatus.signInURLGone]), and an ask would log in afresh under a new key, dropping it.
     */
    private fun watchOwnerLogin(status: TailnetStatus, node: TailnetNode) {
        // The owner's copies stay: a device deleted in the admin console and an expired key look the same here.
        val noPage = status.backendState == "NeedsLogin" && status.authURL.isEmpty() && status.haveNodeKey && mutableState.value !is NodeState.NeedsLogin
        loginLostPolls = if (noPage) loginLostPolls + 1 else 0
        if (!asksForSignInPage(atPoll = loginLostPolls)) return
        log("owner: needs a login and has no sign-in page, asking for one")
        scope.launch(io) { runCatching { node.loginInteractive() } }
    }

    /** Counts polls that found an app host missing from the peers of a connected node; any poll that can't tell starts the count over. */
    private fun watchPeers(status: TailnetStatus) {
        val hosts = guestHosts().map(Discovery::normalizedHost).toSet()
        val absent = if (mutableState.value == NodeState.Ready) GuestProbe.absentHosts(hosts, status) else null
        if (absent == null) {
            absence = PeerAbsence()
            return
        }
        val gone = absence.record(absent, guestSlugs(), status)
        if (gone.isNotEmpty()) onPeersGone(gone)
    }

    private val probeHosts: List<String>
        get() = if (isOwner) Discovery.candidateHosts(mutableStatus.value)
        else GuestProbe.hostsToProbe(guestHosts(), mutableStatus.value, onlineReported)

    /** The network lists this app's computer as offline. It may still answer, so this never stops a probe. */
    fun isListedOffline(host: String): Boolean = onlineReported && Discovery.offlineHosts(setOf(host), mutableStatus.value).isNotEmpty()

    /**
     * Whether a peer's Online in the status can be believed: always for the owner, and for a
     * guest once its network has listed a peer online (see [GuestProbe.reportsOnline]),
     * remembered across launches.
     */
    private val onlineReported: Boolean get() = isOwner || preferences.getBoolean(onlineReportedKey)
    private val onlineReportedKey: String get() = "onlineReported.$id"

    /** A look at [hosts]; only one Ovenlight makes on its own, not [pulled], times the next ([Discovery.lookAgain]). */
    private suspend fun probe(hosts: List<String>, pulled: Boolean = false, firstAnswer: () -> Unit = {}): Discovery.Outcome {
        if (!pulled) lastProbe = now()
        // The quick retries while the node comes up test the path, seconds apart, and a pull can
        // come at will: neither spends a host's early looks.
        val retrying = mutableState.value is NodeState.Retrying
        val arrived = hosts.toSet() - probedHosts.orEmpty().toSet()
        // Hosts count as looked at even when none answers: they come back with a change to the
        // list, or in a minute, not every poll.
        probedHosts = hosts
        val outcome = if (isOwner) {
            Discovery.probe(hosts, fetch(), firstAnswer)
        } else {
            GuestProbe.probe(hosts, fetch(), firstAnswer, ::heard).also {
                if (it.notInvited.isNotEmpty()) onNotInvited(it.notInvited)
                if (it.appNames.isNotEmpty()) onAppNames(it.appNames)
                it.user?.let(onGuestName)
            }.base
        }
        // An owner's laptop or TV without a connector never answers: only app hosts count.
        val watched = if (isOwner) {
            // A newcomer stays watched while a miss still brings it a sooner look, untagged too, as a private app's node just published is.
            val early = newcomers.filterValues { it < Discovery.EARLY_LOOKS }.keys
            Discovery.watchedHosts(hosts, mutableStatus.value, found = mutableDiscovered.value.map { it.host }.toSet(), apps = launcherApps(), seenBefore = seenHosts - early)
        } else {
            hosts.toSet()
        }
        // Seen only by a look whose path worked: one that failed outright says nothing of them.
        if (isOwner && outcome.reachable) seenHosts = seenHosts + hosts
        val missing = watched.filter { outcome.answered[it] != true }.toSet()
        lastProbeMissed = missing.isNotEmpty()
        newcomers = if (!isOwner) emptyMap() else (arrived.associateWith { 0 } + newcomers).filterKeys { it in missing }
            .mapValues { (host, misses) -> if (host in arrived || !retrying && !pulled) misses + 1 else misses }
        stale.looked(answered = outcome.reachable)
        onLooked(outcome.answered.filterValues { it }.keys)
        return outcome
    }

    /**
     * Once the node is up, probes the computers that might serve its apps. Any HTTP answer
     * proves the path works; only failures to connect count as "not yet", retried with backoff.
     */
    private suspend fun checkReachability(current: Int) {
        val hosts = probeHosts
        // The first answer proves the path: apps may load while the rest are still asked.
        val outcome = probe(hosts) { if (current == generation) send(NodeEvent.Reachable) }
        if (current != generation) return
        record(outcome, hosts)
        if (outcome.reachable || hosts.isEmpty()) {
            if (isOwner && mutableDiscovered.value != outcome.apps) mutableDiscovered.value = outcome.apps
            send(NodeEvent.Reachable)
            mutableLooked.value = true
            onAnswers()
        } else {
            send(NodeEvent.Unreachable)
            val state = mutableState.value
            if (state == NodeState.Ready) {
                mutableLooked.value = true
                // Out of retries with none answering: each computer counts as not answering, which
                // dims only the tiles of apps a connector serves ([NodeManager.isOffline]), until a
                // look hears from one.
                keep(hosts.associateWith { false })
            }
            if (state is NodeState.Retrying) {
                delay(min(500.0 * 2.0.pow(state.attempt - 1), 4_000.0).toLong())
            } else if (state == NodeState.Ready && isOwner && mutableDiscovered.value != outcome.apps) {
                mutableDiscovered.value = outcome.apps
            }
        }
    }

    /**
     * Looks again: newly published apps for the owner, and for a guest whether its apps still
     * answer and still admit it. A [pulled] look, which someone can repeat at will, isn't one of
     * the looks whose silence restarts a guest's node ([GuestSilence]), though an answer to it counts.
     */
    suspend fun rediscover(pulled: Boolean = false) {
        if (mutableState.value != NodeState.Ready) return
        val current = generation
        val hosts = probeHosts
        val outcome = probe(hosts, pulled)
        // A node stopped or logged out meanwhile: its answers, and the apps it found, are gone with it.
        if (current != generation) return
        record(outcome, hosts)
        mutableLooked.value = true
        if (outcome.reachable && isOwner && mutableDiscovered.value != outcome.apps) mutableDiscovered.value = outcome.apps
        if (outcome.reachable || hosts.isEmpty()) onAnswers()
        if (isOwner || !silence.record(hosts, outcome.reachable, heard = canHear() && !pulled)) return
        log("$id: no app has answered for a while, restarting the node")
        scope.launch { restart() }
    }

    private fun record(outcome: Discovery.Outcome, hosts: List<String>) {
        // Only a working path, or no computer online at all, says anything about them.
        if (!outcome.reachable && hosts.isNotEmpty()) return
        keep(hosts.associateWith { outcome.answered[it] ?: false })
    }

    private fun keep(answers: Map<String, Boolean>) {
        val at = now()
        for ((host, answered) in answers) {
            heard[host] = Heard(at, answered)
            if (answered) heardHosts += host
        }
        if (answers != mutableAnswers.value) mutableAnswers.value = answers
    }

    /**
     * Checks that this app's host answers through the node. Any HTTP response counts; only
     * failures to connect mean "not yet". A guest asks the connector who it is, so an ended
     * share shows up as [Reach.NotInvited].
     */
    suspend fun canReach(app: WebApp): Reach {
        val fetch = fetch()
        if (mutableState.value != NodeState.Ready || fetch == null) return Reach.Unreachable
        val current = generation
        val host = Discovery.normalizedHost(app.host)
        val reach = if (isOwner) {
            val manifest = app.startURL.resolve(OvenlightManifest.path)
            if (fetchOrNull(fetch, manifest) != null) Reach.Reached else Reach.Unreachable
        } else {
            GuestProbe.whoami(host, fetch, ::heard)
        }
        // A check that outlived its node, by a stop or a restart, or that ended once it was no longer ready, writes nothing.
        if (current != generation || mutableState.value != NodeState.Ready) return reach
        heard[host] = Heard(now(), reach != Reach.Unreachable)
        if (reach != Reach.Unreachable) heardHosts += host
        mutableAnswers.value = mutableAnswers.value?.plus(host to (reach != Reach.Unreachable))
        // Look again in a minute, as after any look that missed a host.
        if (reach == Reach.Unreachable) lookSoon()
        return reach
    }

    /**
     * Brings the next look a minute after the last, as after a look that missed a host. A check
     * ([canReach]) whose host didn't answer calls it, and so does a send through the node whose answer
     * is worth another try (PushRegistration.mayGoAgain), which the look sends again.
     */
    fun lookSoon() {
        lastProbeMissed = true
    }

    /** Each time Ovenlight comes back to the front (see [StaleNode]). */
    fun cameToFront() = stale.reset()

    /**
     * Restarts a stale node (see [StaleNode]), and logs what its status said as the restart
     * began, so the next one shows whether the map poll had ended or the path to its computers
     * had broken: each computer's relay and its last handshake's age as the status was read,
     * hosts hashed. A refused restart takes no turn.
     */
    private suspend fun restartStale() {
        val signs = node?.let { withContext(io) { runCatching { it.statusJSON() }.getOrNull() } }?.let(StaleSigns::decode) ?: StaleSigns()
        val read = Instant.now()
        val hosts = probeHosts
        if (!restart()) return
        stale.restarted(now())
        log("$id: stale, out of its map poll, restarted the node. ${signs.mapPoll()}")
        for (host in hosts) log("$id: ${signs.computer(host, read)}")
    }

    /** A whoami's person ID and name, for [onPersonID] before whatever asked goes on. */
    private suspend fun heard(host: String, id: String, name: String?) = withContext(io) { onPersonID(host, id, name) }

    /**
     * Whether the app itself answers through the node, which [canReach] can't tell: its connector
     * answers that probe itself. A HEAD of the start page goes on to the app, and the connector
     * answers for an app that's down ([AppLoadGate.appIsDown]).
     */
    suspend fun appAnswers(app: WebApp): Boolean {
        val send = makeSession(4_000) ?: return false
        val answer = fetchOrNull({ send(Request.Builder().url(it.toString()).head().build()) }, app.startURL) ?: return false
        return !AppLoadGate.appIsDown(answer.status, answer.header(ConnectorError.header))
    }

    private fun send(event: NodeEvent) {
        val next = NodeMachine.next(mutableState.value, event)
        if (next != mutableState.value) {
            log("$id: state ${mutableState.value.logDescription} -> ${next.logDescription}")
            mutableState.value = next
        }
    }

    // Requests through the node

    /** A short fetch through the node for quick checks and page metadata; null until the node is up. */
    fun fetch(): Fetch? {
        if (node == null) return null
        return cachedFetch ?: clients.session(routeKey, 4_000, 8_000).asFetch().also { cachedFetch = it }
    }

    /** A session through the node with its own timeouts, for claims, admin calls and feedback uploads. */
    fun makeSession(timeoutMillis: Long, totalMillis: Long = timeoutMillis * 2): Send? =
        if (node == null) null else clients.session(routeKey, timeoutMillis, totalMillis)

    /** A session through the node for Keep Warm's copy downloads (see [TailnetClients.copySession]). */
    fun copySession(): Send? = if (node == null) null else clients.copySession(routeKey)

    companion object {
        /**
         * Whether a keyed owner node at NeedsLogin with no page asks for one at poll [atPoll] of
         * that run ([watchOwnerLogin]): at the tenth, then at twice the count each time, so an ask
         * that failed goes again and one whose page is slow to come isn't asked over.
         */
        fun asksForSignInPage(atPoll: Int): Boolean = atPoll >= 10 && atPoll % 10 == 0 && (atPoll / 10).let { it and (it - 1) == 0 }

        /**
         * How long a miss counts as fresh ([missedLately]): the longest a silent host goes
         * between misses while Ovenlight is in front (a minute's look, the 10 second poll and a
         * probe), so one from before a long while away counts for nothing.
         */
        const val MISSED_LATELY_MILLIS = 90_000L
    }
}

/**
 * Every membership's node: the owner's own tailnet (when the owner uses Ovenlight with their
 * own computers) and one guest node per owner whose invite this phone accepted.
 */
class NodeManager(
    private val clients: TailnetClients,
    private val preferences: KeyValueStore,
    val memberships: MembershipStore,
    /** noBackupFilesDir/tailscale: each node's state, never backed up. */
    private val nodesDirectory: File,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val now: () -> Long,
    private val log: (String) -> Unit,
    /** Debug builds take a control server and an auth key from their launch extras. */
    private val debugBuild: Boolean = false,
) {
    /** A different owner tailnet changes routes, so every view made for the old one goes (the pool sets this). */
    var onOwnerSuffixChanged: () -> Unit = {}

    /** A node starts to log out, and ends: the web views it carried go (the pool sets this). */
    var onLoggingOut: (MembershipNode) -> Unit = {}

    /** A Sign Out begins, with the owner's node up or coming up: what has to go through it goes first (the app model sets this). */
    var onOwnerSigningOut: suspend () -> Unit = {}

    /** The owner's node is forgotten: the apps found on the owner's computers go too (the app model sets this). */
    var onOwnerForgotten: suspend () -> Unit = {}

    /** Closes apps' pages, as access ending does, and says whether one was on screen (GuestManager.closePages, which sets this). */
    var closePages: (List<WebApp>) -> Boolean = { false }

    val owner: MembershipNode = node(Membership.ownerID) {
        MembershipNode.Settings(controlURL = ownerControlURL, authKey = debugAuthKey, hostName = hostName)
    }

    private val mutableGuests = MutableStateFlow<Map<String, MembershipNode>>(emptyMap())
    val guests: StateFlow<Map<String, MembershipNode>> = mutableGuests

    /**
     * The owner set Ovenlight up for their own computers. Until then no owner node starts and
     * nothing mentions signing in, so a guest who only opens invites never sees it. Off for the
     * rest of the run, the saved switch left on, after a sign-in's back-out ([backedOut]).
     */
    private val mutableOwnerEnabled = MutableStateFlow(ownerEnabledAtLaunch())
    val ownerEnabled: StateFlow<Boolean> = mutableOwnerEnabled

    /**
     * A sign-in's back-out turned owner mode off for this run, in memory only: the node runs on as
     * it was, and a status from it that holds a login turns owner mode back on ([TailnetStatus.holdsLogin]).
     */
    private var backedOut = false

    /**
     * The saved switch and the owner's saved state together: on with a login saved, owner mode is
     * on; on with none, nothing is signed in to log out, so the folder goes and the switch goes
     * off. A back-out never writes the switch, and a sign-in reaches the disk only with its
     * netmap, so a death anywhere in an attempt leaves one of the two. A launch that finishes a
     * Sign Out ([finishSignOut]) and a debug build's key are left as they are.
     */
    private fun ownerEnabledAtLaunch(): Boolean {
        if (debugAuthKey != null) return true
        if (!preferences.getBoolean(OWNER_ENABLED_KEY)) return false
        val directory = stateDirectory(Membership.ownerID)
        // On the main thread, as the manager is made: no start may race the delete, and both are a few small files.
        if (preferences.getBoolean(SIGN_OUT_PENDING_KEY) || !hasNoLogin(directory)) return true
        directory.deleteRecursively()
        preferences.remove(OWNER_ENABLED_KEY)
        // A lost state folder's: this phone isn't signed in to it.
        preferences.remove(OWNER_SUFFIX_KEY)
        return false
    }

    /** Gives each guest node its hooks (see GuestManager), the ones already made included. */
    var configureGuest: (MembershipNode) -> Unit = {}
        set(value) {
            field = value
            mutableGuests.value.values.forEach(value)
        }

    init {
        memberships.onChange = ::syncGuestNodes
        syncGuestNodes()
    }

    private fun node(id: String, settings: () -> MembershipNode.Settings?) = MembershipNode(
        id, settings, clients, ::stateDirectory, preferences, scope, io, now, log, rememberOwnerSuffix = ::rememberOwnerSuffix,
        pollingPaused = { pollingPaused }, loggingOut = { onLoggingOut(it) }, canHear = { canHear() },
    ).also { node ->
        node.onAnswers = {
            refreshCopies()
            onAnswered()
        }
        node.onLooked = { answered -> onLooked(node, answered) }
        node.onStatus = {
            // Only a running node's statuses come here, none read past a stop ([MembershipNode.stop]).
            if (node.isOwner && backedOut && it.holdsLogin) {
                backedOut = false
                mutableOwnerEnabled.value = true
            }
            if (node.isOwner) when {
                it.holdsLogin -> feed(SignInAttempt.Event.HoldsLogin)
                // Control's yes before the netmap, not a back-out: the landed wait takes it ([watchLanding]).
                it.signInURLGone -> Unit
                else -> feed(SignInAttempt.Event.StillAtSignIn)
            }
            onStatus(node, it)
        }
    }

    /** Runs with each node's status read: each app's push key held to its app node (the app model sets this, see [NodePins]). */
    var onStatus: suspend (MembershipNode, TailnetStatus) -> Unit = { _, _ -> }

    /** Runs after [refreshCopies] each time a node's look has answers: Pilot Light's registrations (the app model sets this). */
    var onAnswered: () -> Unit = {}

    /** Runs after each node's look, with the hosts that answered: the mailbox asks for the others' copies (the app model sets this). */
    var onLooked: (MembershipNode, Set<String>) -> Unit = { _, _ -> }

    /** Set while Ovenlight is away, so no node polls (see AppLifecycle). */
    var pollingPaused = false

    /**
     * Whether the phone could hear an app's answer now, so a guest's look that none answered
     * counts as silence (see [GuestSilence]) and a node coming up is polled quickly: not
     * without a network, nor during an excursion (the app model sets this).
     */
    var canHear: () -> Boolean = { true }

    // The owner's own tailnet (what the launcher and Settings show)

    /** This phone as the tailnet lists it (see [deviceName]). */
    val deviceName: String get() = deviceName(owner.status.value, hostName)

    /** The owner's own computers (see [Discovery.ownersHosts]). */
    val ownersHosts: Set<String> get() = Discovery.ownersHosts(owner.status.value)

    /** The owner's computers online now that could run a connector (see [Discovery.candidateHosts]). */
    val ownersOnlineHosts: Set<String> get() = Discovery.candidateHosts(owner.status.value).toSet()

    /** The owner can manage sharing: signed in and connected. */
    val ownerIsConnected: Boolean get() = mutableOwnerEnabled.value && owner.state.value == NodeState.Ready

    /**
     * Owner mode is on and no account is signed in: the node asks for a login, or it has never
     * been in a tailnet. A signed-in node has no status while it restarts, but its tailnet is
     * remembered, so that doesn't count.
     */
    val ownerHasNoAccount: Boolean
        get() {
            if (!mutableOwnerEnabled.value) return false
            if (owner.state.value is NodeState.NeedsLogin) return true
            return owner.status.value?.account == null && owner.magicDNSSuffixSeen == null
        }

    /** A Sign Out is under way, from its tap to its end: owner mode may be on again by a tap meanwhile. */
    val ownerSignOutPending: Boolean get() = preferences.getBoolean(SIGN_OUT_PENDING_KEY)

    fun enableOwner() {
        val signingOut = ownerSignOutPending
        // A fresh start of the owner's node comes up under a fresh name, since a Sign Out before
        // 1.1.0 left the old one behind. Never once its node has state to start from.
        if (!mutableOwnerEnabled.value && !signingOut && hasNoOwnerState()) preferences.remove(HOST_NAME_KEY)
        backedOut = false
        mutableOwnerEnabled.value = true
        // During a Sign Out only its end saves this, so a force quit till then still finishes it,
        // and turns it on after ([ENABLE_AFTER_SIGN_OUT_KEY]).
        preferences.putBoolean(if (signingOut) ENABLE_AFTER_SIGN_OUT_KEY else OWNER_ENABLED_KEY, true)
        // During a Sign Out the node starts when it ends ([forgetOwner]), under a name made after the old one went.
        if (!signingOut) scope.launch { owner.start() }
    }

    /**
     * Undoes [enableOwner]: Sign Out, and Stop Using My Own Computers before a sign-in. The
     * owner's node logs out and is forgotten with its tailnet, the apps found on the owner's
     * computers go with their data, and the launcher goes back to its welcome when nothing else
     * is saved. Guest nodes are untouched.
     */
    suspend fun disableOwner() = withContext(NonCancellable) {
        backedOut = false
        mutableOwnerEnabled.value = false
        preferences.remove(ENABLE_AFTER_SIGN_OUT_KEY)
        // Owner mode goes first: a force quit between the two writes leaves the node's login with neither key, which a launch finishes (finishSignOut).
        preferences.remove(OWNER_ENABLED_KEY)
        preferences.putBoolean(SIGN_OUT_PENDING_KEY, true)
        // On disk before the node's login goes, so a launch after a death meanwhile finishes the Sign Out.
        withContext(io) { preferences.flush() }
        forgetOwner()
    }

    /**
     * Use a different account, from the wait for this phone's approval or from Set up my computer
     * for an owner signed in: a Sign Out with owner mode on again from its start, so its end
     * starts the owner's node afresh for a new sign-in ([enableOwner] during a Sign Out). The
     * Sign Out runs up to its mark before the tap.
     */
    suspend fun useDifferentAccount() = coroutineScope {
        launch(start = CoroutineStart.UNDISPATCHED) { disableOwner() }
        enableOwner()
    }

    // Connect my computer: one tap to Tailscale's sign-in page

    /**
     * Where a sign-in begun by [signIn] has got to, [SignInStage.None] when none is. [Closing] is
     * the return from a kept-alive page: the welcome stays, its button idle, while the node's
     * next polls say whether the person signed in; a URL gone says they did, and the landed wait
     * takes over ([watchLanding]).
     */
    enum class SignInStage { None, Starting, Slow, Failed, PageOpen, Closing }

    /**
     * A sign-in begun by [signIn], as one value: its [stage], whether its page has gone to the
     * screen ([offered], so no other is), and whether the open page went with Ovenlight's
     * keep-alive ([keptAlive], so the node's polls after its close tell). One begun from an app's
     * Connect cover is [quiet]: nothing shows its progress or offers Cancel, so it ends by itself
     * when it fails, at the 30 second mark, or once the app closes. Closing, [polls] counts the
     * polls since the return that still read the sign-in. Once the node's URL goes, control took
     * the login, and the attempt has [landed]: busy until the node is past its sign-in, it ends at
     * the 30 second mark or a node failure with owner mode on. A back-out undoes only what the first
     * tap turned on, so with [ownerWasEnabled] it just ends; otherwise owner mode goes off for the
     * run, and nothing else ([NodeManager.backedOut]). [on] is all it does: the manager and
     * the activity feed it events and carry out what it returns, and nothing else about an
     * attempt lives anywhere. A recreated activity feeds it nothing, since the attempt lives
     * here, beyond the activity.
     */
    data class SignInAttempt(
        val stage: SignInStage = SignInStage.None,
        val offered: Boolean = false,
        val keptAlive: Boolean = false,
        val quiet: Boolean = false,
        val polls: Int = 0,
        val ownerWasEnabled: Boolean = false,
        val landed: Boolean = false,
    ) {
        enum class Event {
            /** Connect my computer, or Try again; then the Connect cover's. */
            Tapped, TappedOnCover,
            /** The node, heard from since the tap, asks for its sign-in. */
            PageArrived,
            /** The page is on the screen, without or with Ovenlight's keep-alive. */
            Opened, OpenedKeptAlive,
            /** The page went without reaching the screen, or its sheet was replaced or closed, before or after its tab opened. */
            PageGone,
            /** Back from the page's tab. */
            Returned,
            /** Cancel, or Join with invite. */
            Cancelled,
            /** The node is past its sign-in, or owner mode went off. */
            Over,
            NodeFailed,
            /** The 8 and 30 second marks. */
            Slow, Limit,
            /** A poll of the owner's node reads no login ([TailnetStatus.holdsLogin]). */
            StillAtSignIn,
            /** A poll of the owner's node reads a login, which ends a return from a kept-alive page. */
            HoldsLogin,
            /** The app a quiet attempt began over closed. */
            SurfaceGone,
        }

        /** Offer the page, or back out (owner mode off for the run, see [NodeManager.backedOut]). */
        enum class Effect { None, OfferPage, BackOut }

        /**
         * Moves on by [event]. For a tap, [ownerOn] is whether owner mode is on as it comes, which
         * a tap with no attempt under way keeps, and [nodeLanded] whether the node's page already
         * went with no netmap yet ([NodeState.NeedsLogin] with no URL), so the tap waits on it.
         */
        fun on(event: Event, ownerOn: Boolean = false, nodeLanded: Boolean = false): Pair<SignInAttempt, Effect> {
            // A landed login waits on the node with no page of its own to offer, open or lose.
            val waiting = !landed && (stage == SignInStage.Starting || stage == SignInStage.Slow || stage == SignInStage.Failed)
            val same = this to Effect.None
            val ended = SignInAttempt() to Effect.None
            val backedOut = if (ownerWasEnabled) ended else SignInAttempt() to Effect.BackOut
            return when (event) {
                Event.Tapped, Event.TappedOnCover -> SignInAttempt(
                    SignInStage.Starting, offered = nodeLanded, quiet = event == Event.TappedOnCover,
                    ownerWasEnabled = if (stage == SignInStage.None) ownerOn else ownerWasEnabled, landed = nodeLanded,
                ) to Effect.None
                Event.PageArrived -> if (waiting && !offered) copy(offered = true) to Effect.OfferPage else same
                Event.Opened, Event.OpenedKeptAlive -> if (waiting && offered) copy(stage = SignInStage.PageOpen, keptAlive = event == Event.OpenedKeptAlive) to Effect.None else same
                Event.PageGone -> if (offered && (waiting || stage == SignInStage.PageOpen)) ended else same
                Event.Returned -> when {
                    stage != SignInStage.PageOpen -> same
                    keptAlive -> SignInAttempt(SignInStage.Closing, offered = true, ownerWasEnabled = ownerWasEnabled) to Effect.None
                    else -> ended
                }
                Event.Cancelled -> if (stage != SignInStage.None) backedOut else same
                Event.Over -> ended
                Event.NodeFailed -> when {
                    stage == SignInStage.None -> same
                    landed -> ended
                    quiet || stage == SignInStage.Closing -> backedOut
                    else -> copy(stage = SignInStage.Failed, keptAlive = false) to Effect.None
                }
                Event.Slow -> if (stage == SignInStage.Starting) copy(stage = SignInStage.Slow) to Effect.None else same
                Event.Limit -> when {
                    stage != SignInStage.Slow -> same
                    landed -> ended
                    quiet -> backedOut
                    else -> copy(stage = SignInStage.Failed) to Effect.None
                }
                Event.StillAtSignIn -> when {
                    stage != SignInStage.Closing -> same
                    polls + 1 == SIGN_IN_CLOSE_POLLS -> backedOut
                    else -> copy(polls = polls + 1) to Effect.None
                }
                Event.HoldsLogin -> if (stage == SignInStage.Closing) ended else same
                Event.SurfaceGone -> if (quiet && waiting) backedOut else same
            }
        }
    }

    private var attempt = SignInAttempt()

    private val mutableSignInStage = MutableStateFlow(SignInStage.None)
    val signInStage: StateFlow<SignInStage> = mutableSignInStage

    /** A sign-in begun by [signIn] is under way: the welcome screen stays up, with no status pill or Connect card. */
    val signInPending: Boolean get() = mutableSignInStage.value != SignInStage.None

    /** Owner mode was on before [signIn] turned it on, so backing out leaves it on ([SignInAttempt.ownerWasEnabled]). */
    val ownerWasEnabled: Boolean get() = attempt.ownerWasEnabled

    /**
     * Shows Tailscale's sign-in page, and says whether it could (the app model sets this). The
     * wait goes on until [signInPageOpened] or [signInPageGone] says where it went.
     */
    var onSignInPage: (URI) -> Boolean = { false }

    private var signInWait: Job? = null
    private var signInMarks: Job? = null

    init {
        watchLanding()
    }

    /**
     * The landed wait's one way in from the node: the owner's page URL gone with no netmap yet
     * ([NodeState.NeedsLogin] with no URL), with owner mode on, waits as a tap on it does, busy
     * for 30 seconds with no page and no restart. So too for a page the Connect card, Settings or
     * Set up opened with no attempt, and one whose attempt already ended. A quiet attempt's stays quiet.
     */
    private fun watchLanding() {
        scope.launch {
            var before: NodeState = owner.state.value
            owner.state.collect { state ->
                val landed = (before as? NodeState.NeedsLogin)?.url != null && state.landed
                before = state
                if (landed && mutableOwnerEnabled.value) signIn(onCover = attempt.stage != SignInStage.None && attempt.quiet)
            }
        }
    }

    /** The 8 and 30 second marks, from a tap ([signIn]). */
    private fun markTime() {
        signInMarks?.cancel()
        signInMarks = scope.launch {
            delay(SIGN_IN_SLOW_MILLIS)
            feed(SignInAttempt.Event.Slow)
            delay(SIGN_IN_LIMIT_MILLIS - SIGN_IN_SLOW_MILLIS)
            feed(SignInAttempt.Event.Limit)
        }
    }

    /**
     * Connect my computer, or Try again: owner mode on, and the first sign-in page the owner's
     * node reports after this opens by itself ([onSignInPage]). Settings' switch calls
     * [enableOwner] instead, so the page never opens by itself from there. The wait says it's
     * slow at 8 seconds and failed at 30, or when the node fails, and ends once the node is
     * past signing in. Back from the page, [signInPageClosed] says whether the person backed out.
     * From an app's Connect cover, [onCover], nothing shows its progress (see [SignInAttempt.quiet]).
     * A node a back-out left running is used as it is: the page it holds opens, and one whose
     * page went with no netmap yet is waited on, never restarted ([NodeState.NeedsLogin]).
     */
    fun signIn(onCover: Boolean = false) {
        signInWait?.cancel()
        val before = owner.state.value
        val running = mutableOwnerEnabled.value
        val live = running || owner.isRunning
        val retry = live && (before is NodeState.Failed || before == NodeState.Idle)
        if (!running) enableOwner()
        val landed = before.landed
        feed(if (onCover) SignInAttempt.Event.TappedOnCover else SignInAttempt.Event.Tapped, ownerOn = running, nodeLanded = landed)
        markTime()
        signInWait = scope.launch {
            if (retry) launch { owner.restart() }
            // What the node said before a tap that starts it, an old failure or an old page, is
            // left behind until it says something else. With it running, a page it shows opens at once.
            var heard = live && !retry
            combine(mutableOwnerEnabled, owner.state, ::Pair).collect { (enabled, state) ->
                if (state != before) heard = true
                if (!enabled) {
                    feed(SignInAttempt.Event.Over)
                } else if (heard) {
                    // Every state is classed, so one added later has to be: past the sign-in, the node holds a login.
                    when (state) {
                        NodeState.AwaitingApproval, NodeState.Connecting, NodeState.Ready, is NodeState.Retrying -> feed(SignInAttempt.Event.Over)
                        is NodeState.Failed -> feed(SignInAttempt.Event.NodeFailed)
                        is NodeState.NeedsLogin -> state.url?.let { url ->
                            if (feed(SignInAttempt.Event.PageArrived) == SignInAttempt.Effect.OfferPage && !onSignInPage(url)) feed(SignInAttempt.Event.PageGone)
                        }
                        NodeState.Idle, NodeState.Starting -> Unit
                    }
                }
            }
        }
    }

    /**
     * Cancel, or Join with invite, before signing in: undoes only what [signIn] turned on, so
     * with owner mode off before the tap it is off again for the run ([backedOut]).
     */
    fun cancelSignIn() {
        feed(SignInAttempt.Event.Cancelled)
    }

    /**
     * Back from the sign-in's page. When the page went with the keep-alive, the attempt waits
     * for the node's next polls: still at its sign-in for [SIGN_IN_CLOSE_POLLS] of them, it backs
     * out ([backOut]), and a URL gone meanwhile starts the landed wait ([watchLanding]). Without
     * it Android may have frozen Ovenlight behind the page, and a node that hasn't heard of a
     * sign-in yet says the same, so the wait ends at once and owner mode stays on with the Connect card.
     */
    fun signInPageClosed() {
        feed(SignInAttempt.Event.Returned)
    }

    /** The page [onSignInPage] took is on the screen, [keptAlive] when it went with Ovenlight's keep-alive. */
    fun signInPageOpened(keptAlive: Boolean) {
        feed(if (keptAlive) SignInAttempt.Event.OpenedKeptAlive else SignInAttempt.Event.Opened)
    }

    /**
     * The page [onSignInPage] took went without reaching the screen (no browser to show it, or
     * another screen in its place), or its sheet went while it was open: the wait ends, owner
     * mode left on for the Connect card.
     */
    fun signInPageGone() {
        feed(SignInAttempt.Event.PageGone)
    }

    /** The app an attempt from its Connect cover began over closed ([signIn] onCover). */
    fun signInSurfaceGone() {
        feed(SignInAttempt.Event.SurfaceGone)
    }

    /** Moves the attempt on by [event] and carries out what that asks, but for the offer, which the caller makes. */
    private fun feed(event: SignInAttempt.Event, ownerOn: Boolean = false, nodeLanded: Boolean = false): SignInAttempt.Effect {
        val (next, effect) = attempt.on(event, ownerOn, nodeLanded)
        attempt = next
        mutableSignInStage.value = next.stage
        if (next.stage == SignInStage.None) {
            signInWait?.cancel()
            signInMarks?.cancel()
        }
        when (effect) {
            SignInAttempt.Effect.BackOut -> backOut()
            SignInAttempt.Effect.None, SignInAttempt.Effect.OfferPage -> Unit
        }
        return effect
    }

    /**
     * Owner mode off for the run, and nothing else: the node and its state stay as they are, and
     * the saved switch on, since closing or restarting the node would drop a sign-in control took
     * or is about to, whose key lives only in its memory till the netmap.
     */
    private fun backOut() {
        if (!mutableOwnerEnabled.value) return
        backedOut = true
        mutableOwnerEnabled.value = false
    }

    /**
     * The rest of a Sign Out: the computers are told, the owner's node logs out and goes, then
     * what it found. A call while one runs waits for it, and goes again if it marked a Sign Out
     * after that one cleared its mark. A pass that fails throws in each call waiting on it.
     */
    private suspend fun forgetOwner() {
        do {
            val pass = signOut ?: CompletableDeferred<Unit>().also { pass ->
                signOut = pass
                scope.launch {
                    val ended = runCatching { forgetOwnerSteps() }
                    signOut = null
                    pass.completeWith(ended)
                }
            }
            pass.await()
        } while (ownerSignOutPending)
    }

    private var signOut: CompletableDeferred<Unit>? = null

    private suspend fun forgetOwnerSteps() {
        // A Sign Out finished at launch finds the node down: it starts from its saved login, as
        // the logout would start it anyway, and the removals wait for it to come up.
        if (!withContext(io) { hasNoLogin(stateDirectory(Membership.ownerID)) }) owner.start()
        onOwnerSigningOut()
        // Held forgotten till its end, so a start from a return to the front or Reconnect can't bring the old login or name back.
        owner.forget()
        clients.forget(Membership.ownerID)
        // Once the node has stopped, so no discovery from before can bring them back.
        rememberOwnerSuffix(null)
        // The next sign-in, on this tailnet or another, shows up under a new name.
        preferences.remove(HOST_NAME_KEY)
        onOwnerForgotten()
        // Owner mode is on after a Sign Out only if it was tapped on during it, which a force quit
        // may have cut short, and not backed out of since: that stays off for the run.
        val wished = preferences.getBoolean(ENABLE_AFTER_SIGN_OUT_KEY)
        mutableOwnerEnabled.value = wished && !backedOut
        if (wished) preferences.putBoolean(OWNER_ENABLED_KEY, true) else preferences.remove(OWNER_ENABLED_KEY)
        // The marks before the wish: a force quit between them leaves a wish no launch reads,
        // not a mark whose end finds no wish and turns owner mode off.
        preferences.remove(SIGN_OUT_PENDING_KEY)
        preferences.remove(ENABLE_AFTER_SIGN_OUT_KEY)
        // A tap meanwhile saved its wish and started nothing: the node starts here, under a name made after the old one went.
        owner.startAfresh(starting = mutableOwnerEnabled.value)
    }

    /**
     * Finishes a Sign Out the process died during, at launch, through the same steps: the
     * computers are told to forget this phone through the node its saved login brings back,
     * which then logs out so the device doesn't stay listed, and the owner's node state and the
     * apps found on the owner's computers go. Only after a Sign Out that set
     * [SIGN_OUT_PENDING_KEY], which its end clears, or one that left the owner's node state
     * behind, as 1.0.0's did: it never set the key.
     */
    suspend fun finishSignOut() = withContext(NonCancellable) {
        // Whatever owner mode says: a tap that came with the mark waits for the Sign Out's end ([ENABLE_AFTER_SIGN_OUT_KEY]).
        val marked = ownerSignOutPending
        if (!marked && (mutableOwnerEnabled.value || hasNoOwnerState())) return@withContext
        // As a Sign Out marks itself, so a force quit before the end finishes it again at the next launch.
        preferences.putBoolean(SIGN_OUT_PENDING_KEY, true)
        forgetOwner()
    }

    /** Remembers the owner's tailnet (null forgets it). A different one changes routes. */
    fun rememberOwnerSuffix(suffix: String?) {
        if (preferences.getString(OWNER_SUFFIX_KEY) == suffix) return
        if (suffix == null) preferences.remove(OWNER_SUFFIX_KEY) else preferences.putString(OWNER_SUFFIX_KEY, suffix)
        onOwnerSuffixChanged()
    }

    // Lifecycle

    /** Brings every node up: on return to the foreground, and at launch. */
    suspend fun didBecomeActive() = coroutineScope {
        // Read as the nodes start, for their first look, and again for a copy a launch while the
        // phone was locked couldn't read. A look that answered before the read brings its copy.
        scope.launch {
            withContext(io) { CopyStore.shared.warm() }
            refreshCopies()
        }
        owner.cameToFront()
        mutableGuests.value.values.forEach { it.cameToFront() }
        if (mutableOwnerEnabled.value) launch { owner.start() }
        for (node in mutableGuests.value.values) launch { node.start() }
    }

    /**
     * Closes every node, keeping its state: a minute after Ovenlight leaves. Never the owner's at
     * its sign-in ([NodeState.NeedsLogin], with a page or without), by its own state and not an
     * attempt's: a node that needs a sign-in holds nothing worth closing, one control just said yes
     * to holds its key in memory only, and a stale read can only keep it.
     */
    suspend fun closeAll() = coroutineScope {
        if (owner.state.value !is NodeState.NeedsLogin) launch { owner.stop() }
        for (node in mutableGuests.value.values) launch { node.stop() }
    }

    /**
     * Tries the owner's node again (see [MembershipNode.restart]). At a sign-in control took with
     * no netmap yet, which a restart would drop, it waits on that again instead ([signIn]).
     */
    suspend fun restart() {
        if (owner.state.value.landed) signIn() else owner.restart()
    }

    /** Every node looks again ([MembershipNode.rediscover]), [pulled] on a pull down. */
    suspend fun rediscover(pulled: Boolean = false) = coroutineScope {
        if (pulled) owner.pollNow()
        launch { owner.rediscover(pulled) }
        for (node in mutableGuests.value.values) launch { node.rediscover(pulled) }
    }

    // Guest nodes

    /** The node for a guest membership. Null if there is no such membership (it was removed). */
    fun guestNode(membershipID: String): MembershipNode? = mutableGuests.value[membershipID]

    /** Makes the node of each membership that has none, leaving ones too, as memberships load and are added. */
    private fun syncGuestNodes() {
        val made = mutableGuests.value.toMutableMap()
        for (membership in memberships.all) {
            if (made.containsKey(membership.id)) continue
            val id = membership.id
            val node = node(id) {
                memberships[id]?.let { MembershipNode.Settings(it.controlURL.toString(), it.joinKey, it.hostName) }
            }
            made[id] = node
            configureGuest(node)
        }
        mutableGuests.value = made
    }

    /** Removals under way, so a second caller (Leave and the orphan sweep, or two sweeps) waits for the first. */
    private val removals = mutableMapOf<String, Deferred<Unit>>()

    /** Logs a guest node out, deletes its state and forgets the membership. Finishes even when its caller is canceled. */
    suspend fun removeGuest(membershipID: String) = removals.getOrPut(membershipID) {
        scope.async(start = CoroutineStart.LAZY) {
            try {
                val node = mutableGuests.value[membershipID]
                if (node != null) node.forget() else withContext(io) { stateDirectory(membershipID).deleteRecursively() }
                mutableGuests.value = mutableGuests.value - membershipID
                clients.forget(membershipID)
                memberships.delete(membershipID)
            } finally {
                removals.remove(membershipID)
            }
        }
    }.await()

    // Routing

    /** The node an app goes through: its guest membership's, the owner's for hosts on the owner's own tailnet, or none (refused). */
    fun node(app: WebApp): MembershipNode? = Routing.node(app, owner, owner.magicDNSSuffixSeen, ::guestNode)

    /** A fetch for the app's pages and icon, through its node; null until the node is up, and for a refused app. */
    fun fetch(app: WebApp): Fetch? = node(app)?.fetch()

    /** Whether an app's tile shows its computer offline, as every one does while the phone itself has no network ([phoneOnline]). */
    fun isOffline(app: WebApp, phoneOnline: Boolean = true): Boolean {
        val node = node(app) ?: return false
        return isOffline(app.host, app.hasConnector, node.state.value, node.answers.value, node.isListedOffline(app.host), phoneOnline)
    }

    // Keep Warm

    /** The apps whose copies [refreshCopies] keeps fresh, which the app model hands over. */
    var appsForCopies: () -> List<WebApp> = { emptyList() }

    /** The app open or opening, whose page brings its own copy once it has loaded (the app model sets this). */
    var openApp: () -> WebApp? = { null }

    /** When an offline tile's app opens as its Keep Warm copy: when the copy was made. Asked only for offline tiles. */
    fun copyMade(of: WebApp): Instant? = if (KeepWarm.isAvailable(of)) CopyStore.shared.stamp(of.dataStoreID)?.made else null

    /** Changes whenever what [copyMade] says may have, so tiles drawn before the copies' dates were read draw again. */
    val copiesStamped: StateFlow<Int> get() = CopyStore.shared.stamped

    /**
     * Brings new copies of the apps whose computers answered the last look, when due, so a copy
     * is as fresh as the last time Ovenlight was open, not only as the last time its app was.
     * Each node's look runs as it starts and whenever Ovenlight comes to the front, and each
     * fetch waits as a page's does, so the pages loading go first. Only apps that
     * have a copy: the first comes from opening one. None if the app is the [openApp] as the
     * wait ends: its page's own fetch follows its load, and so holds what this visit asked for. A
     * copy built for anyone but the person its computer takes this phone for goes first: one whose
     * drop a page still opening it put off ([dropCopy]).
     */
    fun refreshCopies() {
        for (app in appsForCopies()) {
            if (!KeepWarm.isAvailable(app)) continue
            val stamp = CopyStore.shared.stamp(app.dataStoreID) ?: continue
            val node = node(app) ?: continue
            if (node.state.value != NodeState.Ready || node.answers.value?.get(Discovery.normalizedHost(app.host)) != true) continue
            val person = CopyStore.shared.person(app.dataStoreID)
            if (person != null && person != stamp.person) dropCopy(app) else KeepWarmSession.refreshIfDue(app, copySession(app, node), scope, afterLook = true)
        }
    }

    /** [app]'s computer takes this phone for someone else now ([CopyStore.see]): see [KeepWarmSession.dropCopy]. Whether that closed the page on screen. */
    fun dropCopy(app: WebApp): Boolean {
        val makeSession = copySession(app) ?: return false
        var closedOnScreen = false
        KeepWarmSession.dropCopy(app, { closedOnScreen = closePages(listOf(app)) }, makeSession, scope)
        return closedOnScreen
    }

    /** A session for [app]'s copy through its node (see below), null for an app that keeps no copy or has no node. */
    fun copySession(app: WebApp): (() -> Send?)? = node(app)?.takeIf { KeepWarm.isAvailable(app) }?.let { copySession(app, it) }

    /** A session for [app]'s copy through [node], none for the app open or opening, whose page brings its own. */
    private fun copySession(app: WebApp, node: MembershipNode): () -> Send? = { if (openApp()?.dataStoreID == app.dataStoreID) null else node.copySession() }

    // Configuration

    fun stateDirectory(membershipID: String): File = File(nodesDirectory, membershipID)

    /** No owner's node state on disk, as a phone signed out of its own computers has: what [finishSignOut] and [enableOwner] both read. */
    private fun hasNoOwnerState(): Boolean = !stateDirectory(Membership.ownerID).exists()

    /** The owner's node's name, chosen once so the device keeps it. Guest nodes each have their own. */
    val hostName: String
        get() = preferences.getString(HOST_NAME_KEY) ?: Membership.randomHostName().also { preferences.putString(HOST_NAME_KEY, it) }

    /** Tailscale's control server, or in debug builds the one a launch extra named (a local Headscale). Empty means Tailscale's. */
    private val ownerControlURL: String
        get() = (if (debugBuild) preferences.getString(CONTROL_URL_KEY) else null).orEmpty()

    /** The hosts a page never opens: Tailscale's pages, and the control server the owner (a debug build) or a guest's network runs. */
    val controlHosts: Set<String>
        get() = NavigationPolicy.tailscalePages +
            (listOfNotNull(uri(ownerControlURL)) + memberships.memberships.map { it.controlURL })
                .mapNotNull { it.bareHost?.takeIf(String::isNotEmpty)?.let(Discovery::normalizedHost) }

    /** Debug builds only: a preauth key that skips the interactive login. */
    private val debugAuthKey: String?
        get() = if (debugBuild) preferences.getString(AUTH_KEY_KEY) else null

    companion object {
        const val OWNER_SUFFIX_KEY = "ownTailnetSuffix"
        const val OWNER_ENABLED_KEY = "ownTailnetEnabled"

        /** Set from the start of a Sign Out to its end, as on the iPhone. */
        const val SIGN_OUT_PENDING_KEY = "ownerSignOutPending"

        /** Use My Own Computers tapped during a Sign Out, for a launch that finishes the Sign Out after a force quit. */
        const val ENABLE_AFTER_SIGN_OUT_KEY = "ownerEnableAfterSignOut"

        const val HOST_NAME_KEY = "tailnetHostName"
        const val CONTROL_URL_KEY = "controlURL"
        const val AUTH_KEY_KEY = "authKey"

        /**
         * tsnet uses a node's auth key only while its state holds no login, so only then does a
         * start register with the invite's key. A state that can't be read may hold one.
         */
        fun hasNoLogin(directory: File): Boolean {
            val file = File(directory, "tailscaled.state")
            val data = runCatching { file.readBytes() }.getOrElse { return !file.exists() }
            val state = runCatching { ovenlightJSON.parseToJsonElement(strictUTF8(data)) as? JsonObject }.getOrNull() ?: return false
            return state.keys.all { it == "_machinekey" }
        }

        /**
         * Tiles only speak up when something is wrong: a computer that didn't answer the last
         * probe, or wasn't online to be probed, or a phone with no network, which reaches none of
         * them whatever the node last heard. Otherwise nothing before the node is ready (the
         * launcher shows that) or before the first probe. A look asks a connector's port, so its
         * answer, or silence, speaks only for apps a connector serves: one without dims only on a
         * computer the network lists offline, and a refused tap shows Can't Reach on its own.
         */
        fun isOffline(host: String, hasConnector: Boolean, nodeState: NodeState, answers: Map<String, Boolean>?, listedOffline: Boolean, phoneOnline: Boolean = true): Boolean = when {
            !phoneOnline -> true
            nodeState != NodeState.Ready -> false
            !hasConnector -> listedOffline
            else -> answers != null && answers[Discovery.normalizedHost(host)] != true
        }

        /**
         * The name the tailnet gave this node, which is the one it asked for ([hostName]) unless
         * another device already has it; then the control server adds a suffix.
         */
        fun deviceName(status: TailnetStatus?, hostName: String): String =
            status?.selfNode?.dnsName?.split('.')?.firstOrNull()?.takeIf { it.isNotEmpty() } ?: hostName
    }
}

/** How a guest node checks its apps: `/__ovenlight/whoami` answers 200 for an admitted guest and 403 `not_invited` for anyone else. */
object GuestProbe {
    data class Outcome(
        val base: Discovery.Outcome = Discovery.Outcome(),
        val notInvited: Set<String> = emptySet(),
        /** Each admitted app's name as its connector gives it now, by host. */
        val appNames: Map<String, String> = emptyMap(),
        /** What a host that admitted the guest calls its person now. */
        val user: String? = null,
    )

    /**
     * [firstAnswer] as in [Discovery.probeEach]. [person] hears, as each answer comes in, a host
     * that admitted the guest and the ID of the person it takes the guest for now, with the name it gives them.
     */
    suspend fun probe(hosts: List<String>, fetch: Fetch?, firstAnswer: () -> Unit = {}, person: suspend (host: String, id: String, name: String?) -> Unit): Outcome {
        if (fetch == null || hosts.isEmpty()) return Outcome()
        val responses = Discovery.probeEach(hosts, firstAnswer) { host -> whoamiResponse(host, fetch, person) }
        val reaches = responses.mapValues { it.value?.let(::classify) }
        val answered = reaches.mapValues { it.value != null }
        val admitted = responses.mapNotNull { (host, response) -> response?.takeIf { it.status == 200 }?.let { host to it } }
        val names = admitted.mapNotNull { (host, response) -> appName(response.body)?.let { host to it } }.toMap()
        return Outcome(
            Discovery.Outcome(reachable = answered.containsValue(true), answered = answered), reaches.filterValues { it == Reach.NotInvited }.keys, names,
            admitted.firstNotNullOfOrNull { user(it.second.body) },
        )
    }

    /**
     * The app hosts worth probing: not those whose computer the network lists as offline, which
     * can't answer, once the network is known to report Online ([onlineReported]). Like the
     * owner's offline computers, they are then missing from the answers, so their tiles show
     * Offline at once.
     */
    fun hostsToProbe(hosts: List<String>, status: TailnetStatus?, onlineReported: Boolean): List<String> {
        val normalized = hosts.map(Discovery::normalizedHost).toSet()
        if (!onlineReported) return normalized.sorted()
        return (normalized - Discovery.offlineHosts(normalized, status)).sorted()
    }

    /**
     * Whether the network tells this node its peers' Online state. A control server leaves it out
     * for a node it doesn't tell, and the status then says offline for every peer, so a guest
     * believes it only once it has listed a peer online.
     */
    fun reportsOnline(status: TailnetStatus): Boolean = status.peers.any { it.online }

    /** [person] as in [probe]. */
    suspend fun whoami(host: String, fetch: Fetch, person: suspend (host: String, id: String, name: String?) -> Unit): Reach = whoamiResponse(host, fetch, person)?.let(::classify) ?: Reach.Unreachable

    private suspend fun whoamiResponse(host: String, fetch: Fetch, person: suspend (host: String, id: String, name: String?) -> Unit): FetchResponse? =
        uri("https://$host/__ovenlight/whoami")?.let { fetchOrNull(fetch, it) }
            ?.also { response -> if (response.status == 200) userID(response.body)?.let { person(host, it, user(response.body)) } }

    private fun classify(response: FetchResponse): Reach = classify(response.status, response.header(ConnectorError.header), response.body)

    /** The app's name in an admitted guest's whoami answer, cleaned as an invite's names are. */
    fun appName(body: ByteArray): String? = try {
        InviteLink.label(decodeJSON(ClaimResponse.serializer(), body).appName)
    } catch (_: Exception) {
        null
    }

    /** A guest's whoami `user`, the person's name as it is now (after a move), cleaned as a claim's name is. */
    fun user(body: ByteArray): String? = try {
        val answer = parseJSON(body).jsonObject
        if (answer.string("role") == "guest") InviteLink.label(answer.string("user")) else null
    } catch (_: Exception) {
        null
    }

    /** A guest's whoami `userId`, the person's ID, which a rename keeps and a move changes. */
    fun userID(body: ByteArray): String? = try {
        val answer = parseJSON(body).jsonObject
        if (answer.string("role") == "guest") answer.string("userId")?.takeIf { it.isNotEmpty() } else null
    } catch (_: Exception) {
        null
    }

    /**
     * 403 `not_invited` ends the share for an unclaimed or removed guest; any other answer, even
     * an error page that says "not invited" without the code, means the path works.
     */
    fun classify(status: Int, header: String? = null, body: ByteArray): Reach =
        if (status == 403 && ConnectorError(header, body) == ConnectorError.NotInvited) Reach.NotInvited else Reach.Reached

    /**
     * The app hosts missing from a running node's peers. A node's peers are the nodes its
     * network's policy lets it or them reach, offline ones included, so an app node leaves the
     * list when the owner stops sharing that app with a guest who keeps another (the connector
     * retags the guest's device), and stays in it while its computer is off. Null when the list
     * can't say: the node isn't running, or none of the hosts is in it, which is likelier a
     * partial peer list than every share ended (that removes the device).
     */
    fun absentHosts(hosts: Set<String>, status: TailnetStatus): Set<String>? {
        if (status.backendState != "Running") return null
        val absent = hosts - status.peers.map { Discovery.normalizedHost(it.dnsName) }.toSet()
        return if (absent.size < hosts.size) absent else null
    }
}

/**
 * Looks in a row at a guest's apps, about a minute apart, in which none answered though the
 * network listed some online. A running node never learns that the owner deleted its device
 * (control's refusals only back it off), but a restarted one finds it needs a login, which ends
 * the share (`onLoginLost`). So after a few silent looks the node restarts, then waits twice as
 * long before the next, up to an hour; any answer starts over.
 */
class GuestSilence {
    private var looks = 0
    private var gap = firstRestart

    /** Records one look; true when the node should restart. [heard] is false when the phone couldn't have heard an answer. */
    fun record(probed: List<String>, reachable: Boolean, heard: Boolean = true): Boolean {
        if (reachable) {
            looks = 0
            gap = firstRestart
            return false
        }
        // Nothing listed online says nothing: the computers are asleep. Nor does a phone with no
        // network, or one out on an excursion, which may be frozen.
        if (probed.isEmpty() || !heard) return false
        looks += 1
        if (looks < gap) return false
        looks = 0
        gap = minOf(gap * 2, maxGap)
        return true
    }

    companion object {
        const val firstRestart = 3
        const val maxGap = 60
    }
}

/**
 * A ready node out of its map poll whose computers stopped answering, which only a restart cures:
 * one whose poll ended and hasn't come back, leaving its computers listed as they were. One whose
 * computers still answer, as in an outage of Tailscale's coordination servers, keeps working on
 * the map it holds, and a restart would start it with none (Ovenlight saves no map), so it is left
 * alone. Nothing in the node's status tells a stuck node from a slow return, so the restarts are
 * bounded: a minute out of the poll, only while Ovenlight is in front with a network, after a look
 * since it left the poll that heard no computer, and one per node every [spacing], counted from a
 * restart that ran. Times are in milliseconds on the node's monotonic clock.
 */
class StaleNode {
    private var lastRestart: Long? = null
    private var outOfPoll = 0

    /** Whether the last look since the node left its map poll heard a computer, null before one. */
    private var answered: Boolean? = null

    /** Records a poll of a ready node; true when the node should restart. */
    fun polled(outOfMapPoll: Boolean, canHear: Boolean, now: Long): Boolean {
        outOfPoll = if (outOfMapPoll && canHear) outOfPoll + 1 else 0
        if (outOfPoll == 0) answered = null
        return outOfPoll >= outOfPollLimit && answered == false && lastRestart.let { it == null || now - it >= spacing }
    }

    /** Whether the node looks at its computers now: no look has since it left its map poll, and the next poll could restart it, so that poll knows whether they answer. */
    val needsLook: Boolean get() = outOfPoll >= outOfPollLimit - 1 && answered == null

    /** The node looked at its computers, and [answered] says whether any did. Only a look while the node is out of its map poll counts. */
    fun looked(answered: Boolean) {
        if (outOfPoll > 0) this.answered = answered
    }

    /** A restart [polled] asked for ran: the next waits [spacing]. */
    fun restarted(now: Long) {
        lastRestart = now
    }

    /** Ovenlight came back to the front, or the node started: the polls out of the map poll count again from none. */
    fun reset() {
        outOfPoll = 0
        answered = null
    }

    companion object {
        /** Polls in a row out of the map poll, a minute at the ready node's poll of 10 seconds. */
        const val outOfPollLimit = 6
        const val spacing = 600_000L
    }
}

/** The parts of the node's status a stale restart logs (see [StaleNode]). */
@Serializable
data class StaleSigns(
    @SerialName("Self") val self: Peer? = null,
    @SerialName("Health") val health: List<String> = emptyList(),
    @SerialName("Peer") val peers: Map<String, Peer> = emptyMap(),
) {
    @Serializable
    data class Peer(
        @SerialName("DNSName") val dnsName: String = "",
        @SerialName("Online") val online: Boolean = false,
        @SerialName("Relay") val relay: String = "",
        @SerialName("LastHandshake") val lastHandshake: String = "",
    )

    /** Whether the node was in its map poll, and its health warnings. */
    fun mapPoll(): String = "In its map poll: ${self?.online ?: false}, health warnings: ${health.size}"

    /** [host]'s relay and last handshake, the host and relay hashed. */
    fun computer(host: String, now: Instant): String {
        val peer = peers.values.firstOrNull { Discovery.normalizedHost(it.dnsName) == host }
        val handshake = age(peer?.lastHandshake, now)?.let { "$it s ago" } ?: "none"
        return "computer ${CopyManifest.sha256(host.toByteArray()).take(12)}: relay ${peer?.relay?.ifEmpty { null }?.let { CopyManifest.sha256(it.toByteArray()).take(12) } ?: "-"}, handshake $handshake"
    }

    companion object {
        fun decode(json: String): StaleSigns? = try {
            ovenlightJSON.decodeFromString(serializer(), json)
        } catch (_: Exception) {
            null
        }

        /** Whole seconds since a handshake as Go writes its time, null for none (Go's zero time). */
        fun age(handshake: String?, now: Instant): Long? {
            val at = try {
                OffsetDateTime.parse(handshake ?: return null).toInstant().truncatedTo(ChronoUnit.SECONDS)
            } catch (_: DateTimeParseException) {
                return null
            }
            return if (at.epochSecond > 0) Duration.between(at, now).seconds else null
        }
    }
}

/**
 * Polls in a row that found each app host missing from a guest node's peers. A host missing for
 * [pollsToEnd] polls, a few minutes, is taken as no longer shared; one back in the list starts
 * over.
 */
class PeerAbsence {
    private var polls: Map<String, Int> = emptyMap()

    /**
     * Records one poll's missing hosts; returns those missing for [pollsToEnd] polls or more,
     * every time, so a host skipped once (still being claimed) is caught later.
     */
    fun record(absent: Set<String>): Set<String> {
        polls = absent.associateWith { (polls[it] ?: 0) + 1 }
        return polls.filterValues { it >= pollsToEnd }.keys
    }

    /**
     * Records one poll as [record] does, taking as present each host whose app's tag ([slugs]
     * gives each host's app) a peer in [status] carries. Renaming an app's node in Tailscale keeps
     * its tag, which the guest's access grant points at, while removing the guest from the app
     * retags their device, which takes every node with that tag out of its peers. A host with no
     * slug goes by its name.
     */
    fun record(absent: Set<String>, slugs: Map<String, String>, status: TailnetStatus): Set<String> {
        val tags = status.peers.flatMap { it.tags }.toSet()
        return record(absent.filter { host -> slugs[host]?.let { OvenlightTag.app(it) !in tags } ?: true }.toSet())
    }

    companion object {
        /** Three minutes at the connected node's poll interval. */
        const val pollsToEnd = 18
    }
}

/**
 * The app node each push key was made for, by the Tailscale stable node ID its host was listed
 * under, from a loaded read of the node the app goes through. Every listed host is pinned, keyed or
 * not, so a key made later holds to the node listed before it. A pinned host listed under another
 * ID, keyed or not, is a node made anew ([Verdict.Replaced]): the old one's saved state (a stolen
 * computer's, say) may still hold the key's grant, and what the phone kept from the old node has
 * no place on the new one (PushRegistration.nodeChanged). A keyed host missing from every loaded
 * read for [HOLD] loses its key at the next one ([Verdict.Drop]), and a false drop heals as a fresh
 * key: listed again, the host is pinned at first sight and its next registration makes the key. A
 * host with a verdict keeps its pin until the caller has acted on it. Pins are saved.
 */
class NodePins(val pins: MutableMap<String, Pin>) {
    sealed interface Verdict {
        data class Replaced(val id: String) : Verdict
        data object Drop : Verdict
    }

    @Serializable
    data class Pin(val id: String? = null, val absentSince: Long? = null)

    /** A read's hosts on the node's tailnet, and what each keyed one needs. */
    data class Read(val seen: Set<String>, val verdicts: Map<String, Verdict>)

    /** One read of the node the apps at [hosts] go through, at [now] in milliseconds. */
    fun read(status: TailnetStatus, hosts: Set<String>, keyed: Set<String>, now: Long): Read {
        val suffix = status.tailnet?.magicDNSSuffix
        if (!isLoaded(status) || suffix == null) return Read(emptySet(), emptyMap())
        val listed = status.peers.associate { Discovery.normalizedHost(it.dnsName) to it.id }
        val seen = hosts.filter { it.endsWith(".$suffix") }.toSet()
        val verdicts = mutableMapOf<String, Verdict>()
        for (host in seen) {
            val id = listed[host]
            if (id != null) {
                // No ID tells nothing of which node it is.
                if (id.isEmpty()) continue
                val pinned = pins[host]?.id
                if (pinned != null && pinned != id) verdicts[host] = Verdict.Replaced(id) else pins[host] = Pin(id)
                continue
            }
            if (host !in keyed) continue
            // A clock set back starts the hold again from its time, so it never runs past an hour.
            val since = minOf(pins[host]?.absentSince ?: now, now)
            pins[host] = (pins[host] ?: Pin()).copy(absentSince = since)
            if (now - since >= HOLD) verdicts[host] = Verdict.Drop
        }
        return Read(seen, verdicts)
    }

    companion object {
        const val HOLD = 3_600_000L

        /** The netmap has loaded: Running needs one, Ovenlight saves none (ts_omit_cachenetmap), each map poll's first is whole, and Online says the node is in its poll. */
        fun isLoaded(status: TailnetStatus): Boolean = status.backendState == "Running" && status.selfNode?.online == true
    }
}
