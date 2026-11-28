package com.snowyghost.ovenlight

import java.time.Instant
import java.util.UUID
import kotlin.math.min
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Why joining someone's app didn't work. Guests see them, so every message is neutral but
 * [LockedOut]'s, which names the Tailnet Lock that keeps the owner's network shut to this phone.
 */
enum class JoinError {
    /** The control server refused the key because it was used before. */
    KeyUsed,
    Expired,

    /** The control server refused the key for another reason. */
    KeyRefused,

    /** The connector didn't accept the claim (the invite was canceled or never existed). */
    NotInvited,
    UsedOnAnotherDevice,

    /** The invite is for someone else, and this phone is already set up as another guest. */
    SomeoneElses,

    /** Couldn't reach the owner's network or app in time. The invite is kept to retry. */
    Network,

    /**
     * As [Network], on a node Tailnet Lock keeps out ([TailnetStatus.isLockedOut]): only the owner
     * signing it lets it in. The invite is kept to retry.
     */
    LockedOut,
    Canceled,

    /** The invite is for one of this phone's own apps. */
    OwnApp,

    /**
     * The key registered the node in a network other than the one the invite names, or the app's
     * address is another membership's.
     */
    WrongNetwork,

    /** A group invite's places are all taken, or it ended. */
    GroupFull,

    /** The node's logout to register again is stuck, which only a relaunch ends. The invite is kept for then. */
    Stuck,
    ;

    /** Kept for Try Again: nothing says the invite itself is bad. */
    val isRetryable: Boolean get() = this == Network || this == LockedOut

    /** Whether the invite waits to be joined again, rather than going with the failure. */
    val keepsInvite: Boolean get() = isRetryable || this == Stuck

    /**
     * As registering with a group link's key fails: the connector deletes the key once its last
     * place is taken, so a refused, used or expired one means the group is full or ended.
     */
    fun registering(group: Boolean): JoinError = if (group && this in setOf(KeyRefused, Expired, KeyUsed)) GroupFull else this

    /** As joining fails on a node that runs and that Tailnet Lock may keep out. */
    fun onNode(lockedOut: Boolean): JoinError = if (this == Network && lockedOut) LockedOut else this

    fun title(owner: String, app: String): String = when (this) {
        KeyUsed -> "This invite was already used"
        // A connector expires an invite's key once it's claimed, so "expired" also means used.
        Expired -> "This invite no longer works"
        KeyRefused, NotInvited -> "This invite didn’t work"
        UsedOnAnotherDevice -> "This invite was used on another phone"
        SomeoneElses -> "This invite is for someone else"
        Network -> "Can’t reach $owner’s $app"
        LockedOut -> "$owner needs to sign this phone"
        Canceled -> "Joining canceled"
        OwnApp -> "$app is already yours"
        WrongNetwork -> "This invite leads somewhere else"
        GroupFull -> "This group link is full or has ended"
        Stuck -> "Can’t finish joining $owner’s $app"
    }

    fun message(owner: String, app: String): String = when (this) {
        KeyUsed, UsedOnAnotherDevice -> "Each invite works once. Ask $owner for a new one."
        Expired -> "Invites expire, and each works only once. Ask $owner for a new one."
        // Tailscale's "invalid key" may mean used, canceled or expired; the connector's not_invited never means used.
        KeyRefused -> "It may have been used already, canceled or expired. Ask $owner for a new one."
        NotInvited -> "$owner may have canceled it. Ask $owner for a new one."
        SomeoneElses -> "This phone already joined $owner’s apps under another name. Ask $owner to invite that name instead."
        Network -> "Check that you’re online. $owner’s computer may also be asleep or offline. Try again in a moment, or let $owner know."
        LockedOut -> ConnectionCopy.signThis(owner)
        Canceled -> "Nothing was added to Ovenlight."
        OwnApp -> "This invite is for one of your own apps. Open it from your apps instead."
        WrongNetwork -> "It didn’t lead to $owner’s $app, so Ovenlight added nothing. Ask $owner for a new one."
        GroupFull -> "Ask $owner for an invite of your own."
        Stuck -> ConnectionCopy.stuck
    }

    companion object {
        /**
         * Reads the error the Go core's `up()` fails with, which carries the control server's
         * text unchanged: "authkey already used", "authkey expired" (Headscale), "invalid key:
         * ..." (Tailscale).
         */
        operator fun invoke(upMessage: String): JoinError {
            val text = upMessage.lowercase()
            return when {
                "expired" in text -> Expired
                "already used" in text || "used up" in text -> KeyUsed
                "invalid key" in text || "authkey" in text || "auth key" in text || "not valid" in text -> KeyRefused
                text == "node closed" -> Canceled // MembershipNode.waitUntilUp's and the core's words, never tsnet's
                else -> Network
            }
        }
    }
}

/**
 * An invite's join: its ID within the network it joins, as a membership matches an invite
 * ([Membership.matches]). The ID is the sender's to choose, so another network's link can carry it too.
 */
data class JoinKey(val control: String, val network: String, val invite: String) {
    constructor(invite: InviteLink) : this(invite.control.toString(), invite.networkDomain, invite.invite)
    constructor(invite: String, membership: Membership) : this(membership.controlURL.toString(), membership.networkDomain, invite)
}

/** Where accepting one invite is. */
sealed class JoinPhase {
    data object Joining : JoinPhase()
    data object Claiming : JoinPhase()
    data class Joined(val app: UUID) : JoinPhase()
    data class Failed(val error: JoinError) : JoinPhase()

    /** Someone in the owner's network already has the name typed for a group invite: the join waits for another. */
    data class NameTaken(val name: String) : JoinPhase()

    /**
     * Why a join stopped, in the join screen's title, for a line about it: the launcher's banner
     * and Settings' Shared with You. Null while it's under way or done.
     */
    fun stopReason(owner: String, app: String): String? = when (this) {
        is Failed -> error.title(owner, app)
        is NameTaken -> ConnectionCopy.nameTakenTitle
        Joining, Claiming, is Joined -> null
    }

    /** The taken name, while [typed] (a [InviteLink.guestName]) is still it by the connector's rule ([GuestPerson.sameName]). */
    fun taken(typed: String?): String? = (this as? NameTaken)?.name?.takeIf { typed != null && GuestPerson.sameName(typed, it) }
}

/** The connector's names for an app: its answer to `POST /__ovenlight/claim`, and to `GET /__ovenlight/whoami` too. */
@Serializable
data class ClaimResponse(
    val app: String? = null,
    val appName: String? = null,
    val owner: String? = null,
    /** Who the connector says this phone joined as. */
    val name: String? = null,
) {
    data class Names(val owner: String, val appName: String, val app: String)

    /**
     * The names to save, cleaned like an invite's, with the invite's for any left out. A share
     * already here keeps its owner's name ([keptOwner]) instead of the invite's.
     */
    fun names(invite: InviteLink, keptOwner: String? = null): Names =
        Names(InviteLink.label(owner) ?: keptOwner ?: invite.owner, InviteLink.label(appName) ?: invite.name, InviteLink.label(app) ?: invite.app)
}

object Claim {
    sealed class Step {
        data class Claimed(val response: ClaimResponse) : Step()

        /** Not yet: the connector hasn't seen this device, or answered with a server error. */
        data object Retry : Step()
        data class Failed(val error: JoinError) : Step()

        /** The name sent for a group invite is someone else's. */
        data object NameTaken : Step()
    }

    const val path = "/__ovenlight/claim"

    /** How long a claim keeps trying, in all. */
    val budget: Duration = 25.seconds

    /** One try's timeout: 8 s, or what's left of the budget, but never under 2 s. */
    fun tryTimeout(left: Duration): Duration = left.coerceIn(2.seconds, 8.seconds)

    /**
     * The wait before the next try, doubling from half a second up to 4 s, and no longer than
     * what's left of the budget. Null once it's spent.
     */
    fun wait(after: Int, left: Duration): Duration? {
        if (left <= Duration.ZERO) return null
        return minOf(500.milliseconds * (1 shl min(after, 3)), left)
    }

    sealed class Landing {
        data object InNetwork : Landing()

        /** The node couldn't say (it was just replaced, or didn't answer): try again later. */
        data object Unknown : Landing()

        /**
         * In another network. [leave]: this join registered the node, so it logs out; a node
         * that joined before keeps its login and the owner's other apps.
         */
        data class Elsewhere(val leave: Boolean) : Landing()
    }

    /** Where a guest node is, against the network the invite names. */
    fun landing(invite: InviteLink, suffix: String?, registeredNow: Boolean): Landing {
        if (suffix.isNullOrEmpty()) return Landing.Unknown
        return if (invite.isNetwork(suffix)) Landing.InNetwork else Landing.Elsewhere(leave = registeredNow)
    }

    /**
     * The membership's other app hosts to claim [invite] through before its own: those the
     * node's peers list, online first, as on iOS. An invite under a new name reuses the node, which reaches only the apps it
     * was invited to, and the connector retags it for this one only once the invite is claimed
     * through one of those. None when the node's peers list the invite's host, offline or not,
     * or can't say (see [GuestProbe.absentHosts]), and for a node that just joined with this
     * invite's key, which has no other apps.
     */
    fun through(invite: InviteLink, appHosts: List<String>, status: TailnetStatus?): List<String> {
        val host = Discovery.normalizedHost(invite.host)
        val others = appHosts.map(Discovery::normalizedHost).toSet() - host
        if (status == null || GuestProbe.absentHosts(others + host, status)?.contains(host) != true) return emptyList()
        val listed = status.peers.filter { Discovery.normalizedHost(it.dnsName) in others }
        return (listed.filter { it.online } + listed.filter { !it.online }).map { Discovery.normalizedHost(it.dnsName) }
    }

    /**
     * `waited` tells the owner how long the person waited for the computer ([waited]). [name] is
     * the one typed for a group invite: the connector names a new person by it.
     */
    fun request(invite: InviteLink, host: String = invite.host, waited: Long? = null, name: String? = null): Request {
        val body = buildJsonObject {
            put("key", invite.key)
            waited?.let { put("waited", it) }
            name?.let { put("name", it) }
        }.toString()
        return Request.Builder()
            .url("https://$host$path")
            .post(body.toByteArray().toRequestBody("application/json".toMediaType()))
            .build()
    }

    /**
     * What this phone is called in the invite's network, as its last claim there answered or a
     * look's whoami says now: what a group invite's name field starts with, and who "You joined
     * as" names.
     */
    fun knownName(invite: InviteLink, memberships: List<Membership>): String? =
        memberships.firstOrNull { it.matches(invite) }?.guestName?.takeIf { it.isNotEmpty() }

    /**
     * Whether the invite's owner has the name of someone whose apps this phone has ([shares]:
     * each app's owner and membership), compared as the connector compares names, while no app
     * of that name's comes from the invite's network. A link can say any name; the network is
     * the owner's own.
     */
    fun borrowsAName(invite: InviteLink, shares: List<Pair<String, Membership>>): Boolean {
        val namesakes = shares.filter { GuestPerson.sameName(it.first, invite.owner) }
        return namesakes.isNotEmpty() && namesakes.none { it.second.matches(invite) }
    }

    /**
     * The claims accepted before a group invite's in its membership that it waits for: it goes
     * once they land, through the app this phone then holds, or once they end. A claim waiting
     * for the computer is never dropped for a group link. Not one for an app already here, which
     * the node holds already: such a claim can wait for its computer for days.
     */
    fun ahead(inviteID: String, membership: Membership?, apps: List<WebApp>): List<PendingClaim> {
        val claims = membership?.pendingClaims ?: return emptyList()
        val index = claims.indexOfFirst { it.invite.invite == inviteID }
        if (index <= 0 || !claims[index].invite.isGroup) return emptyList()
        return claims.take(index).filter { claim ->
            apps.none { !it.isStarter && it.membershipID == membership.id && Discovery.normalizedHost(it.host) == Discovery.normalizedHost(claim.invite.host) }
        }
    }

    fun waits(inviteID: String, membership: Membership?, apps: List<WebApp>): Boolean = ahead(inviteID, membership, apps).isNotEmpty()

    /**
     * Whether a group invite's claim registers the membership's node again, with the group's key,
     * as its join starts: a node that joined but holds no app and waits on no other claim can't
     * reach the group's app. One this invite registered keeps its login.
     */
    fun registersAgain(inviteID: String, membership: Membership, apps: List<WebApp>): Boolean {
        val claim = membership.pendingClaims.singleOrNull()?.takeIf { it.invite.invite == inviteID } ?: return false
        return claim.invite.isGroup && membership.joined && claim.registeredNode != true &&
            apps.none { it.membershipID == membership.id && !it.isStarter }
    }

    /**
     * The whole seconds since the invite was accepted, up to 8 days, from a minute up: a claim
     * that waited that long waited for its computer.
     */
    fun waited(since: Instant, now: Instant = Instant.now()): Long? =
        java.time.Duration.between(since, now).seconds.coerceIn(0, 8 * 24 * 3600).takeIf { it >= 60 }

    /**
     * Reads one answer. Only the connector's codes are final: `not_invited`, `used_elsewhere`
     * (for a [group] invite, every place taken), `other_person`, `name_taken`, and a request it
     * refuses (`bad_request`, `not_found`). Anything else, `unknown_caller` (its netmap doesn't
     * have the new device yet), server errors and answers without a code among them, is worth
     * another try.
     */
    fun interpret(status: Int, header: String? = null, body: ByteArray, group: Boolean = false): Step {
        if (status == 200) {
            val response = try {
                decodeJSON(ClaimResponse.serializer(), body)
            } catch (_: Exception) {
                return Step.Retry
            }
            return Step.Claimed(response)
        }
        return when (ConnectorError(header, body)) {
            ConnectorError.NameTaken -> Step.NameTaken
            ConnectorError.UsedElsewhere -> Step.Failed(if (group) JoinError.GroupFull else JoinError.UsedOnAnotherDevice)
            ConnectorError.OtherPerson -> Step.Failed(JoinError.SomeoneElses)
            ConnectorError.NotInvited, ConnectorError.BadRequest, ConnectorError.NotFound -> Step.Failed(JoinError.NotInvited)
            else -> Step.Retry
        }
    }
}

/**
 * What a guest is told once, over the launcher: someone's apps stopped being shared, or a join
 * failed or needs another name with its screen closed. [invite]: the join that brings its screen
 * back to the name field, when there's one to bring back.
 */
data class Notice(val title: String, val message: String, val invite: InviteLink? = null, val id: UUID = UUID.randomUUID()) {
    companion object {
        /** Null while the join's screen asks for another name. */
        fun nameTaken(name: String, invite: InviteLink, screenShown: Boolean): Notice? =
            if (screenShown) null else Notice(ConnectionCopy.nameTakenTitle, ConnectionCopy.nameTaken(name), invite)

        /**
         * The notice for apps taken away together, named by the first one's owner, or none when
         * every one of them is already gone from [listed], the registry's apps, so two sweeps of
         * the same app say so once (`GuestManager.accessEnded` on iOS).
         */
        fun accessEnded(apps: List<WebApp>, listed: List<WebApp>): Notice? {
            val remaining = apps.filter { app -> listed.any { it.id == app.id } }
            val first = remaining.firstOrNull() ?: return null
            return Notice(ConnectionCopy.noLongerSharedTitle, ConnectionCopy.noLongerShared(remaining.map { it.name }, first.sharedBy ?: "Its owner"))
        }

        /** The notice for the owner's apps their computer no longer publishes ([GuestManager.unpublished]). */
        fun unpublished(apps: List<String>) = Notice(ConnectionCopy.unpublishedTitle(apps), ConnectionCopy.unpublished(apps))

        /** The notice for a move that closed [app] on screen. [name]: the new person, as the moving whoami gives them. */
        fun moved(app: WebApp, name: String?) = Notice(ConnectionCopy.movedTitle(name), ConnectionCopy.moved(app.name, app.sharedBy ?: "Its owner", name))
    }
}

/** What accepting an invite would do, for the confirmation sheet (`GuestManager.Preflight` on iOS). */
sealed class Preflight {
    data object Ready : Preflight()
    data class AlreadyAdded(val app: WebApp) : Preflight()

    /** Not joined: one of this phone's own apps, or an address another owner's app has. */
    data class Refused(val error: JoinError) : Preflight()

    companion object {
        /**
         * [ownerSuffix]: the owner's own tailnet, only while owner mode is on and an account is
         * signed in. [memberOf]: the membership the invite belongs to, if there is one yet.
         * [membership] looks a membership up by ID.
         */
        fun of(invite: InviteLink, ownerSuffix: String?, apps: List<WebApp>, memberOf: String?, membership: (String) -> Membership?): Preflight {
            if (ownerSuffix != null && invite.isNetwork(ownerSuffix)) return Refused(JoinError.OwnApp)
            if (AppRegistry.isShared(apps, invite.host, outside = memberOf)) return Refused(JoinError.WrongNetwork)
            val app = apps.firstOrNull { app ->
                val m = app.membershipID?.let(membership) ?: return@firstOrNull false
                m.matches(invite) && Discovery.normalizedHost(app.host) == invite.host
            }
            return if (app != null) AlreadyAdded(app) else Ready
        }
    }
}

/**
 * What a failed join leaves: the phase to show, and whether the invite stops waiting
 * (`GuestManager.fail` on iOS). An invite for an app already here still leaves the app, so it
 * reads as joined rather than failed. A retryable failure keeps the invite: for Try Again, or,
 * with the app here, for its claim to go on once the computer wakes ([GuestManager.accessEnded]),
 * and so does a stuck one, for the relaunch.
 */
data class JoinFailure(val phase: JoinPhase, val dropsInvite: Boolean) {
    companion object {
        /** [invite]: the failed invite while it's still waiting, else null. */
        fun of(error: JoinError, invite: InviteLink?, membershipID: String, apps: List<WebApp>): JoinFailure {
            val host = invite?.let { Discovery.normalizedHost(it.host) }
            val existing = if (error == JoinError.WrongNetwork) {
                null
            } else {
                apps.firstOrNull { !it.isStarter && it.membershipID == membershipID && Discovery.normalizedHost(it.host) == host }
            }
            val phase = existing?.let { JoinPhase.Joined(it.id) } ?: JoinPhase.Failed(error)
            return JoinFailure(phase, dropsInvite = !error.keepsInvite)
        }
    }
}

/**
 * Whether a node that hasn't joined registers with this invite's key: the first waiting
 * invite's (see [Membership.joinKey]).
 */
fun GuestCleanup.isRegistering(membership: Membership, with: String): Boolean =
    !membership.joined && membership.pendingClaims.firstOrNull()?.invite?.invite == with

/** The hosts a guest node probes: its membership's apps, then the invites still being claimed (`GuestManager.wire` on iOS). */
fun GuestCleanup.guestHosts(membership: Membership?, membershipID: String, apps: List<WebApp>): List<String> =
    apps.filter { it.membershipID == membershipID }.map { it.host } + (membership?.pendingClaims?.map { it.invite.host } ?: emptyList())

/** Shared apps whose membership is gone, which can't be reached or checked any more (`GuestManager.collectOrphans` on iOS). */
fun GuestCleanup.stranded(apps: List<WebApp>, membership: (String) -> Membership?): List<WebApp> =
    apps.filter { app -> app.isShared && app.membershipID?.let(membership) == null }

/**
 * The membership with [invite] waiting, added unless it already is (`GuestManager.accept` on
 * iOS). [name] is the one typed for a group invite, kept with the claim until it lands. A trial
 * invite marks the membership a trial's, and a plain one never clears the mark.
 */
fun Membership.awaiting(invite: InviteLink, accepted: Instant = savedNow(), name: String? = null): Membership {
    val marked = if (invite.isTrial && !trial) copy(trial = true) else this
    return if (pendingClaims.any { it.invite.invite == invite.invite }) marked else marked.copy(pendingClaims = pendingClaims + PendingClaim(invite, accepted, name = name))
}

/** The membership with [inviteID]'s claim sending [name] next, after the one typed was taken. */
fun Membership.renaming(inviteID: String, name: String): Membership =
    copy(pendingClaims = pendingClaims.map { if (it.invite.invite == inviteID) it.copy(name = name, nameTaken = null) else it })

/** The membership once the connector refused [inviteID]'s name as taken (see [PendingClaim.nameTaken]). */
fun Membership.nameTaken(inviteID: String): Membership =
    copy(pendingClaims = pendingClaims.map { if (it.invite.invite == inviteID) it.copy(nameTaken = true) else it })

/** The membership once [inviteID]'s key registered its node, when it did (see [PendingClaim.registeredNode]). */
fun Membership.registered(inviteID: String, registered: Boolean): Membership =
    if (!registered) this else copy(pendingClaims = pendingClaims.map { if (it.invite.invite == inviteID) it.copy(registeredNode = true) else it })

/**
 * The membership with [inviteID]'s claim first, so a node that hasn't joined registers with
 * its key (`GuestManager.join` on iOS, which does this only while the membership hasn't joined,
 * then restarts a node started with another).
 */
fun Membership.puttingFirst(inviteID: String): Membership {
    val index = pendingClaims.indexOfFirst { it.invite.invite == inviteID }
    if (index <= 0) return this
    val claims = pendingClaims.toMutableList()
    claims.add(0, claims.removeAt(index))
    return copy(pendingClaims = claims)
}

/**
 * The membership once [invite]'s claim succeeded: the invite stops waiting and the owner's
 * name is the one the claim gave; the guest's name changes only when the claim answered one
 * ([name]), never to the invite's `to` (`GuestManager.join` on iOS).
 */
fun Membership.claimed(invite: InviteLink, owner: String, name: String? = null): Membership = copy(
    pendingClaims = pendingClaims.filter { it.invite.invite != invite.invite },
    ownerName = owner,
    guestName = InviteLink.label(name) ?: guestName,
)
