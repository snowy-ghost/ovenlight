package com.snowyghost.ovenlight

import android.content.Context
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * When an app reached through Ovenlight's node may load its page. Opening the app shows its
 * placeholder at once; the first navigation waits until the node is ready and a probe to that
 * app's host through the node's current proxy answers, so an app that can't be reached shows
 * Can't Reach rather than a failed page.
 */
enum class AppLoadGate {
    /** Ovenlight's own connection isn't ready. */
    Waiting,

    /** Checking that the app's host answers through the current proxy. */
    Probing,

    /** The page may load, and did. */
    Ready,

    /** The host didn't answer in time. */
    Unreachable,

    /** The phone has no network, so nothing was tried; it tries again when one comes. */
    Offline,

    /** The page shows the app's Keep Warm copy, since its computer can't be reached, and goes live once it answers. */
    Copy,
    ;

    enum class Event {
        NodeReady,
        NodeNotReady,
        Reached,
        GaveUp,

        /** Try Again, or Reload from the app menu. */
        Retry,

        /** The first navigation failed at the connection level; check the path again. */
        LoadFailed,

        /** The app's computer, listed offline when the gate gave up, answered a quiet retry. */
        Woke,

        /** The phone has no network. */
        PhoneOffline,

        /** The phone has a network again. */
        PhoneOnline,

        /** The app's Keep Warm copy stands in for its computer. */
        ShowCopy,
    }

    /** On its way to the live app, or there: not given up, and no copy. */
    val headsForLive: Boolean get() = this == Waiting || this == Probing || this == Ready

    /** Written as iOS writes the gate, for Report a Problem's Opening line. */
    val logDescription: String get() = name.replaceFirstChar { it.lowercase() }

    fun next(event: Event): AppLoadGate = when {
        event == Event.Retry -> Waiting
        event == Event.ShowCopy -> Copy
        this == Copy && (event == Event.Reached || event == Event.Woke) -> Ready
        this == Ready && event == Event.LoadFailed -> Waiting
        this == Unreachable && event == Event.Woke -> Ready
        this == Offline && event == Event.PhoneOnline -> Waiting
        // A loaded page stays put through node restarts; a gate that gave up waits for Retry,
        // one that found the phone offline for Retry or a network, and a copy for its computer.
        this == Ready || this == Unreachable || this == Offline || this == Copy -> this
        event == Event.PhoneOffline -> Offline
        this == Waiting && event == Event.NodeReady -> Probing
        this == Probing && event == Event.NodeNotReady -> Waiting
        this == Probing && event == Event.Reached -> Ready
        event == Event.GaveUp -> Unreachable
        else -> this
    }

    companion object {
        /** How long the app's host may take to answer once the node is ready. */
        val reachTimeout: Duration = 10.seconds

        /**
         * How long a live page back on screen probes its computer before giving way to its copy:
         * two probes, the second after WireGuard resends a lost handshake ([AppPage.checkStillLive]).
         */
        val liveReachTimeout: Duration = 5.seconds

        /** How long to wait for the node itself before giving up on this app. */
        val nodeTimeout: Duration = 30.seconds

        /**
         * Whether a node not ready in [state] means the phone's own connection: one that's
         * retrying is up, and only the computers didn't answer.
         */
        fun neverConnected(state: NodeState): Boolean = state !is NodeState.Retrying

        /** Between quiet retries of an app whose computer is listed offline. */
        val quietRetryInterval: Duration = 3.seconds

        /**
         * What a look for a live page's computer makes of the node, for the check as the page
         * comes back and the look after a call that missed ([AppPage.checkStillLive],
         * [AppPage.called]). Only a ready node on a phone that's online can tell whether the
         * computer answers. Sign-in, approval and a stuck node end it: the node's own screen
         * covers the page for them ([Cover.of]), and no waiting gets past it. Otherwise (the node
         * starting, connecting, retrying with no computer answering yet, or failed another way,
         * or the phone offline) the look waits, up to [nodeTimeout], before it counts.
         */
        fun liveLook(state: NodeState, online: Boolean): LiveLook = when {
            state is NodeState.NeedsLogin || state == NodeState.AwaitingApproval || state.isStuck -> LiveLook.Stop
            state == NodeState.Ready && online -> LiveLook.Probe
            else -> LiveLook.Wait
        }

        /**
         * The connector answered for the app, but the app itself isn't running on its computer:
         * every released connector sends a plain-text 502 with the code `unavailable`. The probe
         * can't tell, since the connector answers it.
         */
        fun appIsDown(status: Int, header: String?): Boolean =
            status == 502 && ConnectorError(header, ByteArray(0)) == ConnectorError.Unavailable

        /**
         * Before each new try of a first page whose app is down; then Ovenlight says so itself,
         * rather than showing the connector's text.
         */
        val appDownRetries: List<Duration> = listOf(1.seconds, 2.seconds, 4.seconds)

        /** Report a Problem's words for a first page that came back down after its retries ([appIsDown]). */
        const val appDownFailure = "app not responding (502 unavailable)"

        /**
         * Report a Problem's words for a first page that failed to load: WebView's name for the
         * error (its description, such as `net::ERR_TOO_MANY_REDIRECTS`), else its code. Never an
         * address, or any other text.
         */
        fun loadFailure(code: Int, description: String): String = "page failed (${description.takeIf(netError::matches) ?: "error $code"})"

        private val netError = Regex("net::ERR_[A-Z0-9_]+")
    }
}

/**
 * Whether a live page's own calls (its fetches, sockets and loads) reach its computer, from what
 * the core's proxy saw of them ([TailnetCore.called]). A call that missed starts a look for the
 * computer, and only a look that still can't reach it [confirm] after the miss makes it
 * [failing], so one call that failed doesn't flash a word. A call or a look that reaches it
 * clears it at once, and a miss within [confirm] of one starts no look.
 */
data class CallWatch(
    val missedSince: TimeMark? = null,
    val failing: Boolean = false,
    /** Try again is looking, until the look's answer. */
    val looking: Boolean = false,
    val reachedAt: TimeMark? = null,
) {
    /**
     * A call that missed: the watch with a look starting, or null when one is already under way
     * or the computer just answered.
     */
    fun missed(now: TimeMark): CallWatch? =
        if (missedSince != null || reachedAt?.let { it.elapsedNow() < confirm } == true) null else copy(missedSince = now)

    /** A look that couldn't reach the computer. */
    fun lookMissed(): CallWatch = copy(looking = false, failing = failing || missedSince?.let { it.elapsedNow() >= confirm } == true)

    /** A call or a look reached the computer. */
    fun reached(now: TimeMark): CallWatch = CallWatch(reachedAt = now)

    /** What the chrome shows of it. */
    val shown: CallWatch get() = CallWatch(failing = failing, looking = looking)

    /**
     * The look stopped, the page off screen or Ovenlight away: a miss not yet confirmed goes,
     * and a confirmed one stands unsaid, so a look on return says it again or clears it quietly.
     */
    fun paused(): CallWatch = if (failing) copy(failing = false, looking = false) else CallWatch(reachedAt = reachedAt)

    companion object {
        val confirm: Duration = AppLoadGate.quietRetryInterval
    }
}

/** See [AppLoadGate.liveLook]. */
enum class LiveLook { Probe, Wait, Stop }

/**
 * The gate's [AppLoadGate.nodeTimeout], counted only while the node is busy: a sign-in or an
 * approval waits for the owner as long as they take, and the time starts over after one.
 */
class NodeDeadline(private val clock: TimeSource = TimeSource.Monotonic) {
    private var busySince: TimeMark? = null

    /** What's left for a node now in [state]; no limit while it isn't busy. */
    fun left(state: NodeState): Duration {
        if (!state.isBusy) {
            restart()
            return Duration.INFINITE
        }
        val since = busySince ?: clock.markNow().also { busySince = it }
        return AppLoadGate.nodeTimeout - since.elapsedNow()
    }

    fun restart() {
        busySince = null
    }
}

/** A trial server's words on the join screen ([InviteLink.isTrial]). They name no lender and promise nothing a faked link could misuse. */
object TrialWords {
    const val joinTitle = "Join your trial server?"
    const val joinDetail = "It’s yours for 7 days."
    fun friendDetail(owner: String, app: String) = "$owner shared $app with you. It runs on a 7-day trial server."
}

/**
 * Words for connection states that anyone may see. Only the locked-out ones ([lockedOut],
 * [lockedOutDetail] and [signThis]) name Tailscale, so a guest, who never signs in, can be shown
 * every other one; the owner's own apps get their own words for a few. Copy that asks the owner to
 * act on their Tailscale account lives only in the sign-in card, Settings, the approval prompt over
 * the owner's apps and [lockedOutDetail].
 */
object ConnectionCopy {
    const val connecting = "Connecting…"
    const val stopped = "Ovenlight lost its connection."
    const val couldNotStart = "Ovenlight couldn’t connect."

    /**
     * A start or stop that never ended: only a new process gets past it (see [MembershipNode]).
     * The launcher's card shows [stuckTitle] and [stuckBody]; anywhere it's one line, [stuck].
     */
    const val stuckTitle = "Ovenlight is stuck"
    const val stuckBody = "Swipe it away in your recent apps, then open it again."
    const val stuck = "$stuckTitle. $stuckBody"

    fun connecting(to: String) = "Connecting to $to…"
    fun cantReach(app: String) = "Can’t reach $app"
    /** For an app someone shared, [owner] is who to tell. */
    fun cantReachDetail(owner: String?) = owner?.let { "$it’s computer may be asleep or offline. Try again in a moment, or let $it know." }
        ?: "Its computer may be asleep or offline. Try again in a moment."

    /**
     * [cantReachDetail], or for the owner's own app what to do: on its computer, or when its route
     * is [refused] or its node is [lockedOut], on this phone. When the phone's own connection never
     * came up, it says so. On a node Tailnet Lock keeps out, an app someone shared says who must
     * sign this phone.
     */
    fun cantReachDetail(app: WebApp, refused: Boolean = false, neverConnected: Boolean = false, lockedOut: Boolean = false) = when {
        neverConnected -> notConnected
        app.isShared -> app.sharedBy?.takeIf { lockedOut }?.let(::signThis) ?: cantReachDetail(app.sharedBy)
        refused -> "${app.name} isn’t on the account you’re signed in to. Sign in with the account it’s on, or remove it."
        lockedOut -> lockedOutDetail
        else -> "Your computer may be asleep or offline. Wake it, or run $doctor on it, then try again."
    }

    /** The command that says what's wrong on a computer, in monospace where the app's cover names it. */
    const val doctor = "ovenlight doctor"

    /** The owner's node is locked out ([TailnetStatus.isLockedOut]): [NodeState.summary] and the fix for it. */
    const val lockedOut = "Locked out by Tailnet Lock"
    const val lockedOutDetail =
        "Your Tailscale network uses Tailnet Lock, so this phone can’t reach your apps until you sign it. Find it marked Locked out on the Machines page and sign it from one of your signing devices, then try again."

    /** A guest's node is locked out: only [owner] can let it in ([JoinError.LockedOut]). */
    fun signThis(owner: String) =
        "$owner’s Tailscale network uses Tailnet Lock, which keeps a new phone out until $owner signs it from one of their signing devices. Ask $owner to sign it, then try again."

    // The chrome's label, its handle's tag, its TalkBack click label and its dialog's text, while
    // a live page's own calls can't reach its computer (see CallWatch). The dialog's title is
    // cantReach.
    fun cantReachComputer(owner: String?) = "Can’t reach ${computer(owner)}"
    const val cantReachTag = "Can’t reach"
    const val aboutCantReach = "Show what this means"
    fun callsDetail(app: String, owner: String?, offline: Boolean): String {
        if (offline) return "This phone is offline, so $app can’t save or load anything until it’s back online. Ovenlight leaves the page as it is."
        val whose = if (owner == null) "Your computer" else computer(owner)
        return "$whose isn’t answering, so $app can’t save or load anything until it’s back. Ovenlight leaves the page as it is."
    }

    /** The phone's own connection never came up, so no computer was asked. */
    const val notConnected = "$couldNotStart Check that you’re online, then try again."
    /** The app's cover for [notConnected]. */
    const val couldNotConnect = "Couldn’t connect"
    const val couldNotConnectDetail = "Check that your phone is online, then try again."
    /** The app cover's title for a phone with no network. */
    const val offline = "You’re offline"
    /** The same as a status: the launcher's pill, a tile's badge and TalkBack's state for it. */
    const val offlineStatus = "Offline"
    const val offlineDetail = "Connect to Wi-Fi or mobile data, and Ovenlight tries again."
    /** For an app someone shared, [owner] is who to tell. */
    fun notResponding(app: String, owner: String?) =
        owner?.let { "$app isn’t responding on $it’s computer right now. Try again in a moment, or let $it know." }
            ?: "$app isn’t responding on its computer right now. Try again in a moment."

    /** [notResponding], or for the owner's own app what to run on its computer. */
    fun notResponding(app: WebApp) =
        if (app.isShared) notResponding(app.name, app.sharedBy) else "${app.name} isn’t running on your computer. Run $doctor there, then try again."
    const val pageFailed = "This page couldn’t load. Try again in a moment."
    fun signIn(toOpen: String) = "Sign in to open $toOpen"

    // Apps someone shared, and joining them. Guests see all of these.

    fun sharedBy(owner: String) = "from $owner"
    fun joinTitle(owner: String, app: String) = "Join $owner’s $app?"
    fun joinDetail(owner: String, app: String, to: String): String {
        val who = if (to.isEmpty()) "$owner invited you." else "$owner invited you as $to."
        return "$who $app runs on $owner’s computer. You don’t need an account."
    }

    /** A group invite. The connector names a phone new to the owner's network as typed; one already there joins as its person. */
    fun groupJoinDetail(owner: String, app: String) =
        "$owner shared $app with a group. Type your name so $owner knows who joined. $app runs on $owner’s computer. You don’t need an account."
    const val yourName = "Your name"
    /**
     * Why a name typed for a person, a group or a group's guest can't go: the connector
     * refuses it ([InviteLink.guestName]). Null for one it takes, or while nothing is typed.
     */
    fun nameProblem(typed: String): String? {
        val name = typed.trimmingWhitespaceAndNewlines()
        return when {
            name.isEmpty() || InviteLink.guestName(typed) != null -> null
            name.startsWith("-") -> nameDash
            else -> nameRefused
        }
    }
    const val nameRefused = "Try a shorter name, or one without hidden characters or “=?”."
    const val nameDash = "Try a name that doesn’t start with “-”."
    const val nameTakenTitle = "Choose another name"
    fun nameTaken(name: String) = "Someone already joined as $name. Try another name, like adding a last initial."
    /** Under the name field while it still holds the taken name. */
    fun nameTakenField(name: String) = "Someone already joined as $name"
    const val chooseName = "Choose a name"
    fun appAddress(host: String) = "Address: $host"
    /** On the join sheet, when the invite's owner has the name of one whose apps this phone has from another network. */
    fun otherNetwork(owner: String, host: String) = "This is a different network from the $owner you already have apps from. ${appAddress(host)}"
    fun privateServer(server: String, owner: String) =
        "This invite uses $server, a connection server $owner chose. Join only if you know this invite came from $owner."
    fun joining(owner: String, app: String) = "Joining $owner’s $app…"
    const val joiningDetail = "This can take up to a minute."

    /** An invite whose computer can't be reached yet, opened as the copy it left. */
    fun starterReady(owner: String, app: String) = "You can open a copy of $app now. Ovenlight finishes joining once $owner’s computer is back."
    fun joined(app: String) = "$app is ready"

    /** Under "Echo Board is ready": who shared it, and who the connector says this phone is, so a phone filed under someone else's name shows it. */
    fun joinedDetail(owner: String, name: String?) = "It’s with your apps now, shared by $owner." + (name?.let { " You joined as $it." } ?: "")
    const val noLongerSharedTitle = "No longer shared with you"
    fun noLongerShared(apps: List<String>, owner: String): String {
        val them = if (apps.size == 1) "it and everything it" else "them and everything they"
        return "$owner stopped sharing ${listed(apps)} with you, so Ovenlight removed $them stored on this phone."
    }

    fun unpublishedTitle(apps: List<String>) = apps.singleOrNull()?.let { "$it is no longer published" } ?: "Apps no longer published"
    fun unpublished(apps: List<String>): String {
        val them = if (apps.size == 1) "it and everything it" else "them and everything they"
        val again = if (apps.size == 1) "it" else "one"
        return "Your computer no longer publishes ${listed(apps)}, so Ovenlight removed $them stored on this phone. Publish $again again to bring it back here."
    }

    /** After a move closed the copy on screen. With no name from the connector, the person goes unnamed. */
    fun movedTitle(name: String?) = "Now shared as ${name ?: "another person"}"
    fun moved(app: String, owner: String, name: String?) =
        "$owner moved this phone to ${name ?: "another person"}, so Ovenlight closed $app. Open it again to use it as ${name ?: "that person"}."
    const val joinWithInvite = "Join with invite"
    const val invitePrompt = "Go back to your message and tap the invite link again. Or paste it here, or scan its code."
    const val feedbackSent = "Feedback sent"
    fun feedbackSentDetail(to: String?) = to?.let { "$it will see it." } ?: "It’s in your feedback in People & sharing."
    const val feedbackFailed = "Couldn’t send feedback"
    const val feedbackTooMany = "That’s a lot of feedback for one hour. Try again later."
    const val feedbackNetwork = "Ovenlight couldn’t reach the app’s computer. Try again in a moment."
    const val feedbackOffline = "You’re offline. Your note is kept, so send it again once you’re connected."
    const val reportProblem = "Report a problem"
    fun leaveApps(owner: String) = "Leave $owner’s apps"
    fun leaveTitle(owner: String) = "Leave $owner’s apps?"
    fun leaveDetail(owner: String) =
        "$owner’s apps and everything they stored on this phone will be removed. You’ll need a new invite from $owner to open them again."
    fun stopJoiningTitle(app: String) = "Stop joining $app?"
    fun stopJoiningDetail(owner: String) = "$owner’s invite may not work again after this. If it doesn’t, ask $owner for a new one."
    fun removeSharedDetail(owner: String) =
        "This removes the app and everything it stored on this phone. You’ll need a new invite from $owner to open it again."

    /** "A", "A and B", "A, B, and C", as iOS's list formatter writes English. */
    fun listed(items: List<String>): String = when (items.size) {
        0 -> ""
        1 -> items[0]
        2 -> "${items[0]} and ${items[1]}"
        else -> items.dropLast(1).joinToString(", ") + ", and " + items.last()
    }

    /** Settings' Shared with you row: "Riley", "Riley and Sam", then "3 people". */
    fun sharedSummary(context: Context, owners: List<String>): String =
        if (owners.size <= 2) listed(owners) else context.englishQuantity(R.plurals.sharing_people_count, owners.size, owners.size)
}
