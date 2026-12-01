package com.snowyghost.ovenlight

import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Invites' starter copies, from Pilot Light's mailbox (the app model's MailboxRefresh). */
interface Starters {
    /** The invite's starter copy, opened into a new data store ([Mailbox.openStarter]), or null. */
    suspend fun open(claim: PendingClaim): Mailbox.Starter?

    /** Deletes a store's copy, unless [unlessShowing] and it's on screen now. */
    suspend fun removeCopy(storeID: UUID, unlessShowing: Boolean = false)
}

/**
 * Guest memberships from invites: joining, claiming, resuming an interrupted join, and taking
 * apps away when their owner stops sharing them. Main thread only, like the registry; [scope]
 * runs on it.
 */
class GuestManager(
    private val nodes: NodeManager,
    private val registry: AppRegistry,
    private val router: Router,
    private val scope: CoroutineScope,
    /** Milliseconds on a clock that stops while the phone sleeps, for the claim's budget. */
    private val now: () -> Long,
    private val log: (String) -> Unit,
    /** The phone has a network (see [TailnetCore.online]). */
    private val isOnline: () -> Boolean = { true },
    /** The date, for how long a claim waited. */
    private val wallClock: () -> Instant = ::savedNow,
    /** A claim landed for an app already here: its push key is made anew (PushRegistration.renew). */
    private val renewPushKey: suspend (WebApp) -> Unit = {},
    /** A removal is still owed through a membership's node (PushRegistration.owes). */
    private val owesRemoval: (String) -> Boolean = { false },
    /** The owner removed a membership's device, so nothing is owed through it (PushRegistration.deviceRemoved). */
    private val deviceRemoved: (String) -> Unit = {},
) {
    private val mutablePhases = MutableStateFlow<Map<JoinKey, JoinPhase>>(emptyMap())

    /** Invites being accepted this session. */
    val phases: StateFlow<Map<JoinKey, JoinPhase>> = mutablePhases
    val notice = MutableStateFlow<Notice?>(null)

    /** Notices that came while another showed, in the order they came. */
    private val waitingNotices = ArrayDeque<Notice>()

    private val inFlight = mutableSetOf<JoinKey>()

    /** The last join queued for each membership; each waits for the one before. */
    private val joins = mutableMapOf<String, Job>()
    private val verifying = mutableSetOf<UUID>()

    private val store: MembershipStore get() = nodes.memberships

    /** Where starter copies come from, once the app model sets it; none without. */
    var starters: Starters? = null

    init {
        nodes.configureGuest = ::wire
        nodes.closePages = ::closePages
    }

    fun phase(invite: InviteLink): JoinPhase? = mutablePhases.value[JoinKey(invite)]

    /** The key of the join of [inviteID] in [membershipID], while that membership is saved. */
    private fun key(inviteID: String, membershipID: String): JoinKey? = store[membershipID]?.let { JoinKey(inviteID, it) }

    private fun setPhase(key: JoinKey, phase: JoinPhase?) {
        mutablePhases.value = if (phase == null) mutablePhases.value - key else mutablePhases.value + (key to phase)
    }

    private fun setPhase(inviteID: String, membershipID: String, phase: JoinPhase?) {
        key(inviteID, membershipID)?.let { setPhase(it, phase) }
    }

    private fun wire(node: MembershipNode) {
        val id = node.id
        node.guestHosts = { GuestCleanup.guestHosts(store[id], id, registry.apps) }
        // A node renamed in Tailscale leaves under its old name and stays under its app's tag.
        node.guestSlugs = {
            registry.apps.filter { it.membershipID == id }.mapNotNull { app -> app.slug?.let { Discovery.normalizedHost(app.host) to it } }.toMap()
        }
        node.onNotInvited = { hosts ->
            store[id]?.let { membership ->
                for (app in GuestCleanup.revokedApps(membership, registry.apps, hosts)) scope.launch { verifyAccess(app) }
            }
        }
        node.onAppNames = { names -> registry.renameShared(id, names) }
        // Moving the phone to another person renames it there.
        node.onGuestName = { name -> if (store[id]?.let { it.guestName != name } == true) store.update(id) { it.copy(guestName = name) } }
        // As each whoami answers: whom each app's computer takes this phone for (CopyStore.person), whose copy a change brings.
        // A change that closes the copy on screen says so, with the name the same answer gives.
        node.onPersonID = { host, person, name ->
            val moved = registry.apps.filter { app ->
                app.membershipID == id && Discovery.normalizedHost(app.host) == host && CopyStore.shared.see(person, app.dataStoreID)
            }
            if (moved.isNotEmpty()) {
                scope.launch {
                    val closed = moved.filter(nodes::dropCopy).firstOrNull() ?: return@launch
                    val notice = Notice.moved(closed, name)
                    show(notice)
                }
            }
        }
        // The connector can't say "not invited" through a path that's gone: the owner stopped
        // sharing an app with a guest who keeps another (see GuestProbe.absentHosts).
        node.onPeersGone = { hosts ->
            store[id]?.let { membership ->
                val gone = GuestCleanup.revokedApps(membership, registry.apps, hosts)
                if (gone.isNotEmpty()) {
                    log("$id: ${hosts.sorted().joinToString(", ")} left the peers")
                    accessEnded(gone)
                }
            }
        }
        // A lost login means the owner removed this phone only once it had joined: a first join
        // passes through NeedsLogin briefly.
        node.onLoginLost = {
            val membership = store[id]
            if (membership?.joined == true) {
                log("$id: the owner removed this device")
                // Their connector forgot this phone with the device, so the membership owes it nothing.
                deviceRemoved(id)
                val apps = registry.apps.filter { it.membershipID == id }
                val waiting = membership.pendingClaims.firstOrNull()
                if (waiting == null) {
                    if (apps.isEmpty()) scope.launch { nodes.removeGuest(id) } else accessEnded(apps)
                } else {
                    // An invite accepted since, as after the owner invited this phone again: the
                    // node registers again with its key (Membership.joinKey), and only the apps go.
                    store.update(id) { it.copy(joined = false) }
                    accessEnded(apps, deviceRemoved = true)
                    scope.launch {
                        node.logOutAndForget()
                        node.start()
                        resume(waiting.invite.invite, id)
                    }
                }
            }
        }
    }

    /** Whether the app's host has an invite still being claimed in its membership, as the app added from a starter copy has. */
    fun isClaiming(app: WebApp): Boolean = claimFor(app) != null

    private fun claimFor(app: WebApp): PendingClaim? {
        val membership = app.membershipID?.let { store[it] } ?: return null
        return membership.pendingClaims.firstOrNull { Discovery.normalizedHost(it.invite.host) == Discovery.normalizedHost(app.host) }
    }

    /** The app added from the invite's starter copy, while its claim waits. */
    fun starterApp(invite: InviteLink): WebApp? {
        val id = membershipID(invite) ?: return null
        return registry.apps.firstOrNull { it.starterInvite == invite.invite && it.membershipID == id }
    }

    /** A look found these hosts answering: the claims waiting on them go on. */
    fun resumeClaims(membershipID: String, answered: Set<String>) {
        for (claim in store[membershipID]?.pendingClaims.orEmpty()) {
            if (Discovery.normalizedHost(claim.invite.host) in answered) resume(claim.invite.invite, membershipID)
        }
    }

    /** Whether it started the join again. */
    private fun resume(inviteID: String, membershipID: String): Boolean {
        val key = key(inviteID, membershipID)
        if (key == null || key in inFlight) return false
        val phase = mutablePhases.value[key]
        if (phase is JoinPhase.Failed && !phase.error.isRetryable) return false
        // A taken name is sent again only once another is typed (rename), and says so again after a relaunch.
        val claim = store[membershipID]?.pendingClaims?.firstOrNull { it.invite.invite == inviteID }
        if (claim?.nameTaken == true) {
            setPhase(key, JoinPhase.NameTaken(claim.name.orEmpty()))
            return false
        }
        scope.launch { run(inviteID, membershipID) }
        return true
    }

    // Joining

    /** What accepting this invite would do, for the confirmation sheet. */
    fun preflight(invite: InviteLink): Preflight {
        // As last seen, so an owner's own link opened before the node reports isn't joined as a guest's.
        val ownerSuffix = if (nodes.ownerEnabled.value) nodes.owner.magicDNSSuffixSeen else null
        return Preflight.of(invite, ownerSuffix, registry.apps, store.membership(invite)?.id, store::get)
    }

    /** What this phone is called in the invite's network ([Claim.knownName]). */
    fun knownName(invite: InviteLink): String? = Claim.knownName(invite, store.memberships)

    /** Whether the invite borrows the name of an owner whose apps this phone has, from another network ([Claim.borrowsAName]). */
    fun borrowsAName(invite: InviteLink): Boolean {
        val shares = registry.apps.mapNotNull { app ->
            val membership = app.membershipID?.let { store[it] }?.takeUnless { app.isStarter || it.leaving } ?: return@mapNotNull null
            (app.sharedBy ?: membership.ownerName) to membership
        }
        return Claim.borrowsAName(invite, shares)
    }

    /** Whether the invite's key registered this phone ([PendingClaim.registeredNode]), so withdrawing may spend it. */
    fun registered(invite: InviteLink): Boolean =
        store.memberships.any { m -> m.matches(invite) && m.pendingClaims.any { it.invite.invite == invite.invite && it.registeredNode == true } }

    /** The membership whose claim waits on this invite. */
    fun membershipID(invite: InviteLink): String? =
        store.memberships.firstOrNull { m -> m.matches(invite) && m.pendingClaims.any { it.invite.invite == invite.invite } }?.id

    /**
     * Joins the owner's network with the invite's key (or reuses the node already there for
     * this owner), claims the invite at the app's connector, and adds the app. [name] is the one
     * typed for a group invite, kept with the claim until it lands.
     */
    suspend fun accept(invite: InviteLink, name: String? = null) {
        (preflight(invite) as? Preflight.Refused)?.let {
            setPhase(JoinKey(invite), JoinPhase.Failed(it.error))
            return
        }
        // Claimed again even for an app already here: after the owner removed it, a new
        // invite must reach the connector (an old link just fails quietly). An existing
        // membership keeps its names until this invite's claim succeeds.
        val membership = (store.membership(invite) ?: Membership(invite)).awaiting(invite, name)
        store.upsert(membership)
        start(invite.invite, membership.id)
    }

    /**
     * Runs the join, or, for a group invite's claim waiting for those before it ([Claim.waits]),
     * starts those: it follows them (see [run]), and one waiting for another name follows its rename.
     */
    private suspend fun start(inviteID: String, membershipID: String) {
        val membership = store[membershipID]
        val ahead = Claim.ahead(inviteID, membership, registry.apps)
        if (ahead.isNotEmpty()) {
            setPhase(inviteID, membershipID, JoinPhase.Joining)
            val started = ahead.filter { resume(it.invite.invite, membershipID) }
            if (started.isNotEmpty() || ahead.any { it.nameTaken == true || key(it.invite.invite, membershipID) in inFlight }) return
        }
        run(inviteID, membershipID)
    }

    /** Sends a group invite's claim again with another name, after the one typed was taken. */
    suspend fun rename(invite: InviteLink, name: String) {
        val id = membershipID(invite) ?: return
        store.update(id) { it.renaming(invite.invite, name) }
        setPhase(JoinKey(invite), null)
        run(invite.invite, id)
    }

    /** Try Again after a network failure. */
    suspend fun retry(invite: InviteLink) {
        val id = membershipID(invite) ?: return
        start(invite.invite, id)
    }

    /**
     * Withdraws from an invite that hasn't finished. A membership left with nothing leaves;
     * one that keeps another invite stops a node registering with this one's key (the next
     * start registers with the next invite's).
     */
    suspend fun cancel(invite: InviteLink) = withContext(NonCancellable) {
        setPhase(JoinKey(invite), null)
        membershipID(invite)?.let { cancel(invite.invite, it) }
    }

    private suspend fun cancel(inviteID: String, id: String) {
        val membership = store[id] ?: return
        setPhase(JoinKey(inviteID, membership), null)
        if (membership.pendingClaims.none { it.invite.invite == inviteID }) return
        val starter = registry.apps.firstOrNull { it.starterInvite == inviteID && it.membershipID == id }
        store.update(id) { m -> m.copy(pendingClaims = m.pendingClaims.filter { it.invite.invite != inviteID }) }
        starter?.let { registry.remove(it.id) }
        collectOrphans()
        if (store[id] != null && GuestCleanup.isRegistering(membership, inviteID)) nodes.guestNode(id)?.stop()
        // A group claim that waited for this one goes on.
        val next = membership.pendingClaims.getOrNull(1)
        if (membership.pendingClaims.first().invite.invite == inviteID && next != null && Claim.waits(next.invite.invite, membership, registry.apps) && store[id] != null) {
            resume(next.invite.invite, id)
        }
    }

    /**
     * Removes an app from the launcher. A starter withdraws its invite with it, so its claim can't
     * open it again: like any app someone shared, it takes a new invite to come back.
     */
    suspend fun remove(app: WebApp) = withContext(NonCancellable) {
        val invite = app.starterInvite
        val id = app.membershipID
        if (invite != null && id != null) cancel(invite, id)
        registry.remove(app.id)
    }

    /** Finishes joins interrupted by a relaunch or a lost connection. */
    suspend fun resumePending() {
        // A starter copy past its invite's expiry stops opening, once it's off screen.
        val now = wallClock()
        for (app in registry.apps) {
            if (app.starterExpires?.isBefore(now) == true) starters?.removeCopy(app.dataStoreID, unlessShowing = true)
        }
        for (membership in store.memberships) {
            for (claim in membership.pendingClaims) resume(claim.invite.invite, membership.id)
        }
    }

    /** Runs to the end even when its caller is canceled, as iOS's join does in a task of its own. */
    private suspend fun run(inviteID: String, membershipID: String) = withContext(NonCancellable) {
        val key = key(inviteID, membershipID)
        if (key == null || !inFlight.add(key)) return@withContext
        try {
            // One invite at a time per membership: a node that hasn't joined registers with one
            // key, and the next invite needs the node started over with its own.
            setPhase(key, JoinPhase.Joining)
            inOrder(membershipID) { join(inviteID, membershipID, key) }
        } finally {
            inFlight.remove(key)
        }
        // The group claims that waited for this one go on, or say why they still wait.
        val membership = store[membershipID]
        if (membership == null || Claim.waits(inviteID, membership, registry.apps)) return@withContext
        for (claim in membership.pendingClaims) {
            if (claim.invite.isGroup && claim.invite.invite != inviteID) resume(claim.invite.invite, membershipID)
        }
    }

    private suspend fun inOrder(membershipID: String, work: suspend () -> Unit) {
        val previous = joins[membershipID]
        val job = scope.launch {
            previous?.join()
            work()
        }
        joins[membershipID] = job
        job.join()
        if (joins[membershipID] === job) joins.remove(membershipID)
    }

    /**
     * Every phase it writes goes to [key], the join's from its start: looked up again, a key would
     * be gone with a membership deleted meanwhile, and the last write, which clears what an
     * earlier one said, would be lost.
     */
    private suspend fun join(inviteID: String, membershipID: String, key: JoinKey) {
        nodes.guestNode(membershipID)?.let { node ->
            val ahead = Claim.ahead(inviteID, store[membershipID], registry.apps)
            // One ahead waits for another name, whose rename carries this on: it waits joining, as [start] leaves it.
            if (ahead.any { it.nameTaken == true }) return
            if (ahead.isNotEmpty()) {
                log("invite $inviteID waits for the claims before it")
                return fail(inviteID, membershipID, key, JoinError.Network, node)
            }
        }
        store[membershipID]?.takeIf { Claim.registersAgain(inviteID, it, registry.apps) }?.let {
            // Registered again with the group's key, its node is a new device.
            log("$membershipID: no app and no other claim, registering again for group invite $inviteID")
            nodes.guestNode(membershipID)?.let { node ->
                if (!node.logOutAndForget(untilStuck = true)) return fail(inviteID, membershipID, key, JoinError.Stuck, node)
            }
            store.update(membershipID) { it.copy(joined = false) }
        }
        val invite = pendingInvite(inviteID, membershipID)
        val node = nodes.guestNode(membershipID)
        if (invite == null || node == null) {
            setPhase(key, null)
            return
        }
        // With no network, waiting can't help: it says so now, and tries again as Ovenlight comes to the front.
        if (!isOnline()) return fail(inviteID, membershipID, key, JoinError.Network, node)
        // Put this invite's key first, and restart a node started with another.
        val membership = store[membershipID]
        if (membership != null && !membership.joined && membership.pendingClaims.firstOrNull()?.invite?.invite != inviteID) {
            store.update(membershipID) { it.puttingFirst(inviteID) }
            node.stop() // after any start under way, which then closes its node
        }

        log("joining ${invite.host} (invite $inviteID, membership $membershipID)")
        val wasJoined = store[membershipID]?.joined == true
        var up: JoinError? = JoinError.Canceled
        // A return to the front can replace a node, which ends this wait; keep waiting on the
        // new node while the invite is still wanted.
        for (attempt in 0 until 5) {
            if (!node.isRunning) node.start(withinMillis = 45_000) // a slow start isn't a failed join
            up = if (store[membershipID]?.joined == true) {
                waitForRunning(node, timeoutMillis = 30_000)
            } else {
                node.waitUntilUp(timeoutMillis = 45_000)?.let { JoinError(upMessage = it) }
            }
            if (up != JoinError.Canceled || pendingInvite(inviteID, membershipID) == null) break
            delay(500)
        }
        if (pendingInvite(inviteID, membershipID) == null) {
            setPhase(key, null) // canceled by the person
            return
        }
        if (up != null) return fail(inviteID, membershipID, key, up.registering(group = invite.isGroup), node)
        // The key must have put the node in the network the invite names; a link that pairs
        // someone's app with another network's key would otherwise claim there.
        val suffix = node.magicDNSSuffix()
        when (val landing = Claim.landing(invite, suffix, registeredNow = !wasJoined)) {
            Claim.Landing.InNetwork -> Unit
            Claim.Landing.Unknown -> return fail(inviteID, membershipID, key, JoinError.Network, node)
            is Claim.Landing.Elsewhere -> {
                log("invite $inviteID names ${invite.networkDomain} but the node is in ${suffix.orEmpty()}")
                if (landing.leave) node.logOutAndForget()
                return fail(inviteID, membershipID, key, JoinError.WrongNetwork, node)
            }
        }
        // Only a node that started with no saved login registered with this invite's key: one that
        // logged in with another invite's and never joined reuses that login.
        val registered = node.registeredWith == invite.key
        store.update(membershipID) { it.copy(joined = true).registered(inviteID, registered) }

        val apps = registry.apps.filter { it.membershipID == membershipID }.map { it.host }
        val status = node.readStatus()
        val through = Claim.through(invite, apps, status)
        if (through.isNotEmpty()) log("${invite.host} isn't among the peers, claiming through ${through.joinToString(", ")}")
        // One stopped while the status was read never shows Claiming, and sends no claim.
        if (pendingInvite(inviteID, membershipID) == null) {
            setPhase(key, null)
            return
        }
        setPhase(key, JoinPhase.Claiming)
        // A computer listed offline won't answer the claim soon: its starter copy, if it left one, opens meanwhile.
        if (node.isListedOffline(invite.host)) openStarter(inviteID, membershipID, status)
        val pending = store[membershipID]?.pendingClaims?.firstOrNull { it.invite.invite == inviteID }
        // None for a claim held up only by the phone's own network, which a starter copy wouldn't have shortened.
        val outcome = claim(invite, node, through, pending?.outOfReach?.let { Claim.waited(it, wallClock()) }, pending?.name)
        // Claimed through another app, the device's new tag reaches the node in a moment: the app
        // is added once it has, so it opens.
        if (outcome is Claim.Step.Claimed && through.isNotEmpty()) waitForPeer(node, invite.host, timeoutMillis = 30_000)
        if (pendingInvite(inviteID, membershipID) == null) {
            setPhase(key, null) // canceled while claiming; nothing is added
            return
        }
        when (outcome) {
            is Claim.Step.Claimed -> {
                // A share already here keeps its owner's name when the answer leaves it out: the link's is its sender's.
                val kept = store[membershipID]?.ownerName?.takeIf { owner ->
                    owner.isNotEmpty() && registry.apps.any { it.membershipID == membershipID && !it.isStarter }
                }
                val names = outcome.response.names(invite, kept)
                val here = registry.apps.any { it.membershipID == membershipID && Discovery.normalizedHost(it.host) == invite.host && !it.isStarter }
                if (AppRegistry.isShared(registry.apps, invite.host, outside = membershipID)) return fail(inviteID, membershipID, key, JoinError.WrongNetwork, node)
                // A starter app for the host, whichever invite opened it, is the one returned. One
                // that couldn't be saved keeps the claim, which the connector answers again.
                val app = registry.addShared(names.appName, invite.host, names.app, membershipID, names.owner)
                    ?: return fail(inviteID, membershipID, key, JoinError.Network, node)
                // A `removed` sealed to its old key before this claim, as a deferred wake or the
                // relay can still bring, would otherwise end access just given again.
                if (here) renewPushKey(app)
                store.update(membershipID) { it.claimed(invite, names.owner, outcome.response.name) }
                log("claimed ${invite.host}")
                setPhase(key, JoinPhase.Joined(app.id))
                node.rediscover()
            }
            is Claim.Step.Failed -> fail(inviteID, membershipID, key, outcome.error, node)
            Claim.Step.NameTaken -> {
                val taken = pending?.name.orEmpty()
                log("invite $inviteID: the name is taken")
                store.update(membershipID) { it.nameTaken(inviteID) }
                setPhase(key, JoinPhase.NameTaken(taken))
                Notice.nameTaken(taken, invite, screenShown = router.showsInvite(JoinKey(invite)))?.let { notice ->
                    show(notice)
                }
            }
            Claim.Step.Retry -> {
                openStarter(inviteID, membershipID, node.readStatus())
                fail(inviteID, membershipID, key, JoinError.Network, node)
            }
        }
    }

    /**
     * Adds the app from the invite's starter copy, when its connector left one in the mailbox and
     * the link's signing key signed it, so it opens while the claim waits for the computer. Not
     * for an app already here, which keeps its own storage. Only for a host the node's [status]
     * lists, online or offline: a guest's tag reaches only the owner's app nodes, so a listed host is
     * the real one, while a link relayed with a made-up host and the relayer's own signing key opens
     * nothing. A guest who already has another of the owner's apps gets no starter for a new one
     * until the retag lists its host, so none while the computer is off.
     * Called where the claim finds its computer out of reach, it first notes the first such moment,
     * with a network, whether or not a starter opens: the claim's wait counts from it.
     */
    private suspend fun openStarter(inviteID: String, membershipID: String, status: TailnetStatus?) {
        if (isOnline() && store[membershipID]?.pendingClaims?.any { it.invite.invite == inviteID && it.outOfReach == null } == true) {
            val at = wallClock()
            store.update(membershipID) { m ->
                m.copy(pendingClaims = m.pendingClaims.map { if (it.invite.invite == inviteID && it.outOfReach == null) it.copy(outOfReach = at) else it })
            }
        }
        val starters = starters ?: return
        val claim = store[membershipID]?.pendingClaims?.firstOrNull { it.invite.invite == inviteID } ?: return
        val invite = claim.invite
        if (invite.sign == null || !isOnline()) return
        if (status?.peers?.any { Discovery.normalizedHost(it.dnsName) == invite.host } != true) return
        if (registry.apps.any { it.membershipID == membershipID && Discovery.normalizedHost(it.host) == invite.host }) return
        val starter = starters.open(claim) ?: return
        // The claim may have landed or been withdrawn meanwhile.
        if (pendingInvite(inviteID, membershipID) == null) return starters.removeCopy(starter.storeID)
        log("${invite.host}: opening its starter copy while the claim waits")
        // The membership's owner name stays until a claim gives one, and the claim's names replace the link's on this app.
        registry.addShared(
            invite.name, invite.host, invite.app, membershipID, store[membershipID]?.ownerName ?: invite.owner,
            dataStoreID = starter.storeID, starterExpires = starter.expires, starterInvite = inviteID,
        ) ?: starters.removeCopy(starter.storeID)
    }

    private suspend fun fail(inviteID: String, membershipID: String, key: JoinKey, joinError: JoinError, node: MembershipNode) {
        // Offline, being online is the first thing to fix.
        val error = if (isOnline()) joinError.onNode(lockedOut = node.isLockedOut) else joinError
        log("invite $inviteID failed: $error")
        val invite = pendingInvite(inviteID, membershipID)
        val failure = JoinFailure.of(error, invite, membershipID, registry.apps)
        // One stopped meanwhile says nothing.
        setPhase(key, if (invite == null) null else failure.phase)
        // A node that never joined shouldn't sit on a refused or unused key; the next start
        // registers with the next invite's key.
        if (store[membershipID]?.joined == false) node.stop()
        if (!failure.dropsInvite) return
        // The app this invite's starter copy added isn't one already here: a final failure takes it.
        val starter = registry.apps.firstOrNull { it.starterInvite == inviteID && it.membershipID == membershipID }
        store.update(membershipID) { m -> m.copy(pendingClaims = m.pendingClaims.filter { it.invite.invite != inviteID }) }
        starter?.let { registry.remove(it.id) }
        collectOrphans()
        // Gone for good with its screen closed, it says why once the screens have closed, as access ending does.
        if (invite != null && failure.phase is JoinPhase.Failed && !router.showsInvite(JoinKey(invite))) {
            val notice = Notice(error.title(invite.owner, invite.name), error.message(invite.owner, invite.name))
            show(notice)
        }
    }

    private fun pendingInvite(inviteID: String, membershipID: String): InviteLink? =
        store[membershipID]?.pendingClaims?.firstOrNull { it.invite.invite == inviteID }?.invite

    /** For a node that already joined: waits until it runs again. Null once it does. */
    private suspend fun waitForRunning(node: MembershipNode, timeoutMillis: Long): JoinError? =
        if (withTimeoutOrNull(timeoutMillis) { node.status.first { it?.backendState == "Running" } } != null) null else JoinError.Network

    /** Waits until [host] is among the node's peers, for up to [timeoutMillis]. */
    private suspend fun waitForPeer(node: MembershipNode, host: String, timeoutMillis: Long) {
        withTimeoutOrNull(timeoutMillis) {
            while (node.readStatus()?.peers?.any { Discovery.normalizedHost(it.dnsName) == host } != true) delay(500)
        }
    }

    /**
     * Posts the invite's key to the app's connector, at the first host in [through] that answers,
     * else at the invite's own (see [Claim.through]), trying each again every round, as a
     * computer can come back during the claim. Right after joining, the connector may not
     * know the device yet, so connection failures and "Unknown caller" retry for up to
     * [Claim.budget] in all (docs/protocol.md), each try with a new session from the node,
     * which may have been replaced meanwhile. The budget is kept on [now], which stops while the
     * phone sleeps, and a try always follows a wait, so a suspension by itself doesn't fail the
     * claim.
     */
    private suspend fun claim(invite: InviteLink, node: MembershipNode, through: List<String>, waited: Long?, name: String?): Claim.Step {
        val deadline = now() + Claim.budget.inWholeMilliseconds
        var attempt = 0
        while (true) {
            for (host in through + invite.host) {
                val timeout = Claim.tryTimeout((deadline - now()).milliseconds).inWholeMilliseconds
                val session = node.makeSession(timeout, timeout) ?: break
                val response = fetchOrNull { session(Claim.request(invite, host, waited, name)) } ?: continue
                val step = Claim.interpret(response.status, response.header(ConnectorError.header), response.body, group = invite.isGroup)
                if (step != Claim.Step.Retry) return step
                log("claim answered ${response.status}, trying again")
                break
            }
            delay(Claim.wait(after = attempt, left = (deadline - now()).milliseconds) ?: return Claim.Step.Retry)
            attempt += 1
        }
    }

    /** Shows [notice] once nothing covers the launcher, after any notice already showing, so two shares ending together are each said. */
    private fun show(notice: Notice) {
        router.afterClear { if (this.notice.value == null) this.notice.value = notice else waitingNotices.addLast(notice) }
    }

    /** Once the notice showing was answered, the next one waiting. */
    fun showWaitingNotice() {
        if (notice.value == null) waitingNotices.removeFirstOrNull()?.let(::show)
    }

    // Access ending

    /** Checks with the app's connector, and takes the app away if it answers "not invited". */
    suspend fun verifyAccess(app: WebApp) {
        if (!app.isShared || app.id in verifying) return
        val node = nodes.node(app) ?: return
        verifying += app.id
        try {
            if (node.canReach(app) == Reach.NotInvited) accessEnded(listOf(app))
        } finally {
            verifying -= app.id
        }
    }

    /**
     * Closes the apps' pages, one on screen first: as access to them ends, and as a move makes the
     * copy one shows another person's (KeepWarmSession.dropCopy). Whether one was on screen.
     */
    fun closePages(apps: List<WebApp>): Boolean {
        val onScreen = router.openApp.value?.let { open -> apps.any { it.id == open.id } } == true
        if (onScreen) router.openApp.value = null
        for (app in apps) registry.discard(app.id)
        return onScreen
    }

    /**
     * Takes apps away whose owner stopped sharing them: closes them, wipes their data, and says so
     * once. [deviceRemoved], as a lost login with an invite waiting: an app a waiting invite names
     * goes too, without a word, since its data is the removed device's and the claim adds it
     * afresh. Only a waiting invite's starter copy stays.
     */
    fun accessEnded(apps: List<WebApp>, deviceRemoved: Boolean = false) {
        // Until its claim lands, an invite's computer says this phone isn't invited: the claim goes on instead.
        if (!deviceRemoved) for (app in apps) claimFor(app)?.let { resume(it.invite.invite, app.membershipID ?: return@let) }
        val ended = apps.filter { app -> (if (deviceRemoved) !isWaitingStarter(app) else !isClaiming(app)) && registry.apps.any { it.id == app.id } }
        if (ended.isEmpty()) return
        val notice = Notice.accessEnded(ended.filter { !isClaiming(it) }, registry.apps)
        log("access ended for ${ended.joinToString(", ") { it.host }}")
        closePages(ended)
        scope.launch {
            for (app in ended) registry.remove(app.id)
            collectOrphans()
            // The notice waits for the app and any sheet to close.
            if (notice != null) show(notice)
        }
    }

    /**
     * Takes the owner's apps off this phone that their computer no longer publishes
     * ([OwnerSharing.unpublished]), as [accessEnded] takes a guest's: closes them, wipes their
     * data and says so once. Their hosts stay undismissed, so publishing one again brings it back.
     * Each is read from the list as it is now: one shared, or added by its address
     * ([WebApp.addedByAddress]) since the pass began, stays.
     */
    fun unpublished(apps: List<WebApp>) {
        val ids = apps.map { it.id }.toSet()
        val gone = registry.apps.filter { it.id in ids && it.id !in unpublishing && !it.isShared && it.discovered && !it.addedByAddress }
        if (gone.isEmpty()) return
        log("unpublished ${gone.joinToString(", ") { it.host }}")
        unpublishing += gone.map { it.id }
        closePages(gone)
        scope.launch {
            for (app in gone) registry.remove(app.id, dismiss = false)
            unpublishing -= gone.map { it.id }.toSet()
            show(Notice.unpublished(gone.map { it.name }))
        }
    }

    /** Apps [unpublished] is taking off, so a second pass before they're gone says nothing again. */
    private val unpublishing = mutableSetOf<UUID>()

    /** An app added from the starter copy of an invite still waiting in its membership. */
    private fun isWaitingStarter(app: WebApp): Boolean {
        val invite = app.starterInvite ?: return false
        return store[app.membershipID ?: return false]?.pendingClaims?.any { it.invite.invite == invite } == true
    }

    /**
     * Leaves someone's network on purpose: removes their apps and data, and logs out, once each
     * app's connector has been told (see [collectOrphans]). Its waiting invites' phases go too, so
     * the same invite opened again asks to join (as one whose app is gone does, see JoinInvite).
     */
    suspend fun leave(membershipID: String) = withContext(NonCancellable) {
        store[membershipID]?.let { m -> mutablePhases.value -= m.pendingClaims.map { JoinKey(it.invite.invite, m) }.toSet() }
        store.update(membershipID) { it.copy(pendingClaims = emptyList()) }
        for (app in registry.apps.filter { it.membershipID == membershipID }) registry.remove(app.id)
        // Leaving at once too, so the same invite accepted before its node is gone makes a membership of its own.
        store.update(membershipID) { it.copy(leaving = true) }
        if (!owesRemoval(membershipID)) nodes.removeGuest(membershipID)
    }

    /**
     * Memberships left with no app and no invite waiting log out and delete their state. One
     * whose node still owes a connector word that its apps went leaves every screen, but its
     * node stays, logged in, until that word goes or is given up on: a connector never told
     * would go on sealing copies and sending notifications to this phone.
     */
    suspend fun collectOrphans() {
        for (membership in store.leaving) if (!owesRemoval(membership.id)) nodes.removeGuest(membership.id)
        // With either list unread, or an entry of one, what it names would look orphaned.
        if (!registry.readInFull || !store.readInFull) return
        // A shared app whose membership is gone can't be reached or checked any more.
        for (app in GuestCleanup.stranded(registry.apps, store::get)) registry.remove(app.id)
        for (id in GuestCleanup.orphans(store.memberships, registry.apps)) {
            if (owesRemoval(id)) {
                store.update(id) { it.copy(leaving = true) }
                continue
            }
            log("$id: no apps left, leaving")
            nodes.removeGuest(id)
        }
    }
}
