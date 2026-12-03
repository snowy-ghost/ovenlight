package com.snowyghost.ovenlight

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Pilot Light's registrations: this phone registers each app's push key ([PushKeys]) with the
 * app's connector, through the app's node, which makes the connector seal copies for it in the
 * mailbox. A registration carries a push address only to a connector whose last reply said it
 * has something to send (`push`): the address is one per install, so owners comparing theirs
 * could otherwise tie this phone's apps together. The first such reply starts Firebase, and each
 * reply that changes it registers its app again at once. Once no reply says so, Firebase's
 * registration and installation ID go, whether or not its start gave an address, tried again
 * until Google confirms. Main thread only, like the nodes; [scope] runs on it.
 *
 * The address and each app's grant go only once the relay holds the grant for this phone's
 * address (see [syncGrants]).
 */
class PushRegistration(
    private val keys: PushKeys,
    private val preferences: KeyValueStore,
    private val nodes: NodeManager,
    private val scope: CoroutineScope,
    private val notices: Notices,
    private val address: PushAddress,
    /** The apps as they are now, read at each registration, so a fresh process never takes the list for empty. */
    private val apps: () -> List<WebApp>,
    /** Whether [apps] holds every saved app (AppRegistry.readInFull): no channel goes while it doesn't. */
    private val appsReadInFull: () -> Boolean = { true },
    private val now: () -> Instant = Instant::now,
    private val log: (String) -> Unit = {},
    /** How long a Sign Out waits for the removals it sends, in milliseconds. */
    private val removalsWaitMillis: Long = TIMEOUT,
    /** Where the key file is read and written. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Pilot Light's relay, which sends to this phone only for the grants it holds (see [syncGrants]). */
    private val relay: String = PilotLightRelay.PRODUCTION,
    /** A session straight to the relay (PilotLightRelay.session). None reaches it by default, so a test never does. */
    private val relaySession: Send = { null },
    /** Leaves a tapped notification for the host, not open yet, at its app's start page, or drops it once the host is [gone] (Router.forgetPage). */
    private val forgetPage: (host: String, gone: Boolean) -> Unit = { _, _ -> },
    /** Closes every page at the hosts, as their app node changes ([followNodes]). */
    private val closePages: (hosts: Set<String>) -> Unit = {},
    /** Android's API level (Build.VERSION.SDK_INT in the app): from 33, Android shows notifications only once asked. */
    private val sdk: Int = 0,
) {
    /**
     * What each connector took since Ovenlight last came to the front, through this phone's node as
     * it is now ([followNodes]). Each launch and return sends every registration once more, so a
     * connector that lost them, or was updated to take them, gets them, and its answer says what
     * changed there since (Pilot Light bought on another phone, say); a connector doesn't rewrite
     * one that hasn't changed.
     */
    private val sent = ConcurrentHashMap<String, String>()

    /** The StableID this phone's node had at the last read of each [slot]'s node ([followNodes]). */
    private val selves = ConcurrentHashMap<String, String>()

    /**
     * The registration whose reply last changed a computer's `push`: a reply to one that differs from it only by the address
     * can't change it back until one agrees with it or Ovenlight comes to the front again, so a computer that replies to the
     * registration with the address one way and the one without it the other can't register again, put the grants, and delete and
     * start Firebase without end. A switch flipped meanwhile changes the registration, and its reply is taken.
     */
    private val changedBy = ConcurrentHashMap<String, String>()

    /** The hosts whose last registration said `alerts` only because Ovenlight hasn't asked yet ([due]): see [replied]. */
    private val unaskedAlerts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Registrations and removals on their way, by [slot]: through one node to one host, one at a time. */
    private val sending = mutableMapOf<String, Job>()

    /** The slots whose job in [sending] is a removal. */
    private val removing = mutableSetOf<String>()

    /** Registrations on their way, by [slot], that say something out of date: each is sent again once it's done. */
    private val stale = mutableSetOf<String>()
    private val misses = CopyMisses(preferences)

    private val enabled = MutableStateFlow(notices.enabled)

    /** Android shows Ovenlight's notifications at all, as it said at the last return or change. */
    val notificationsEnabled: StateFlow<Boolean> = enabled

    private val sleepShows = MutableStateFlow(sleep())

    /** Android shows the Offline Alert ([sleep]), as it said at the last return or change. */
    val sleepAlertShows: StateFlow<Boolean> = sleepShows

    /** The channels made, by ID, with their names, so a look makes none again. */
    private var channels: Map<String, PushChannel>? = null

    /** The hosts whose notifications this phone turned off, in the app's menu. */
    private var off: Set<String>
        get() = preferences.getString(OFF_KEY)?.let { runCatching { json.decodeFromString<Set<String>>(it) }.getOrNull() }.orEmpty()
        set(value) = preferences.putString(OFF_KEY, json.encodeToString(value.sorted()))

    /** The hosts whose connector's last reply said it has something to send. */
    private var wanted: Set<String>
        get() = preferences.getString(WANTED_KEY)?.let { runCatching { json.decodeFromString<Set<String>>(it) }.getOrNull() }.orEmpty()
        set(value) = preferences.putString(WANTED_KEY, json.encodeToString(value.sorted()))

    /** The hosts whose connector's last reply said it has Pilot Light (`notifies`), so the app can send this phone notifications. */
    private var notifying: Set<String>
        get() = preferences.getString(NOTIFIES_KEY)?.let { runCatching { json.decodeFromString<Set<String>>(it) }.getOrNull() }.orEmpty()
        set(value) {
            preferences.putString(NOTIFIES_KEY, json.encodeToString(value.sorted()))
            withPilotLight.value = value
        }

    private val withPilotLight = MutableStateFlow(notifying)

    /** [notifying] as it changes, so an app's open menu shows its Notifications switch as the reply comes ([showsSwitch]). */
    val pilotLightHosts: StateFlow<Set<String>> = withPilotLight

    /** The hosts whose connector took this phone's registration at least once, so it holds one until it's told to forget it. */
    private var registered: Set<String>
        get() = preferences.getString(REGISTERED_KEY)?.let { runCatching { json.decodeFromString<Set<String>>(it) }.getOrNull() }.orEmpty()
        set(value) = preferences.putString(REGISTERED_KEY, json.encodeToString(value.sorted()))

    /** This phone's FCM address, once Firebase started and gave one: an installation ID, or on older Play services a registration token. */
    var fcmAddress: String?
        get() = preferences.getString(ADDRESS_KEY)
        private set(value) {
            if (value == fcmAddress) return
            if (value == null) preferences.remove(ADDRESS_KEY) else preferences.putString(ADDRESS_KEY, value)
            // The new address is claimed, and the old one's row goes.
            claimDue = true
            deleteDue = true
            refused = null
            updateGrants()
        }

    /** The relay may be asked for a challenge, or one answered again, as once after each launch, return to the front and new address (see [syncGrants]). */
    private var claimDue = true

    /** Retired addresses may be deleted at the relay, as once after each launch, return to the front and new address. */
    private var deleteDue = true

    /** The grant hashes of the set the relay last refused, held back from each look for a registration until the relay takes a set or Ovenlight comes to the front again. */
    private var refused: List<String>? = null

    /** One call to the relay at a time, so each seq follows the one before. */
    private val relayCalls = Mutex()

    /** A challenge that came while bound has its PUT on the way ([answerClaim]): another one starts none. */
    private var healing = false

    /**
     * Firebase was started, whether or not it gave an address, and Google hasn't confirmed its
     * registration and installation ID deleted since: they go once no connector wants an
     * address (rule 6).
     */
    private var deleteOwed: Boolean
        get() = preferences.getBoolean(DELETE_OWED_KEY)
        set(value) = if (value) preferences.putBoolean(DELETE_OWED_KEY, true) else preferences.remove(DELETE_OWED_KEY)

    /** A connector has something to send this phone. Whether Firebase can run now decides only when it starts (see [followWanted]). */
    private val wantsAddress: Boolean get() = wanted.isNotEmpty()

    /**
     * What Firebase last failed at since Ovenlight came to the front: a start that gave no
     * address (true) or a deletion Google didn't confirm (false). It's tried again after the
     * next return, not at each look or reply, and a deletion also by [retryDelete].
     */
    private var failed: Boolean? = null

    /**
     * Firebase's registration is due its refresh, once after each return to the front while an
     * address is held: with auto-init off, Firebase never runs the weekly check itself, so an
     * address Google dropped would never be replaced (see [followWanted]).
     */
    private var refreshDue = false

    /** A reply said an app can send notifications (see [askFor]). */
    var onNotifies: () -> Unit = {}

    /** Firebase gave this phone an address, a first or a new one. */
    var onAddress: () -> Unit = {}

    /** Firebase is starting, refreshing or stopping. */
    private var changingAddress = false

    /** A removal owed through a guest membership's node went, or was given up on (see [owes]). */
    var onRemovalSettled: () -> Unit = {}

    /**
     * Registers each app whose computer answered its node's last look, when due, and sends each
     * removal still owed. A start of Firebase that gave no address, or a deletion Google didn't
     * confirm, is tried again first, once after each return to the front ([failed]), as is the
     * refresh of a registration held ([refreshDue]).
     */
    fun registerAll() {
        val apps = apps()
        makeChannels(apps)
        followWanted()
        retryPending()
        for (app in apps) {
            if (!app.hasConnector) continue
            val node = nodes.node(app) ?: continue
            if (node.state.value != NodeState.Ready || node.answers.value?.get(Discovery.normalizedHost(app.host)) != true) continue
            registerIfDue(app, node)
        }
    }

    /**
     * Ovenlight came to the front: every app registers again at its computer's next answer (see
     * [sent]), what Firebase last failed at is tried again ([failed]), Firebase's registration
     * is refreshed ([refreshDue]), and what the relay didn't take goes again ([syncGrants]).
     */
    fun cameToFront() {
        // Back from Android's settings, say.
        enabled.value = notices.enabled
        sleepShows.value = sleep()
        sent.clear()
        changedBy.clear()
        failed = null
        refreshDue = true
        claimDue = true
        deleteDue = true
        refused = null
        updateGrants()
        queueOwed()
    }

    /**
     * Android's notification settings changed, or this phone's address did: every app registers
     * again, as at a launch, so `alerts`, `sleep` and the address follow.
     */
    fun registerAgain() {
        enabled.value = notices.enabled
        sleepShows.value = sleep()
        sent.clear()
        stale += sending.keys
        registerAll()
    }

    /**
     * Sends this phone's registration to the app's connector, when due. Signed out, or signing
     * out (see [ownerSigningOut]), the owner's computers are only told to forget this phone.
     */
    fun registerIfDue(app: WebApp, node: MembershipNode) {
        if (node === nodes.owner && !nodes.ownerEnabled.value) return
        registerIfDue(app, node) { node.makeSession(TIMEOUT) }
    }

    /**
     * The tests' road: with no node, an answer here never brings a look ([lookSoon]). [session]: a
     * session through the app's node, null while it can't make one.
     */
    internal fun registerIfDue(app: WebApp, session: () -> Send?) = registerIfDue(app, null, session)

    /** Through [node], when known, which an answer worth another try brings a look soon ([lookSoon]). */
    private fun registerIfDue(app: WebApp, node: MembershipNode?, session: () -> Send?) {
        // Every registration goes through here, so none goes through the owner's node once a Sign Out is marked.
        if (app.membershipID == null && nodes.ownerSignOutPending) return
        val host = Discovery.normalizedHost(app.host)
        val slot = slot(host, app.membershipID)
        // One sent stands until something it says changes (see registerAgain) or Ovenlight comes to the front, unless copies were missed since.
        // A removal owed through the same node goes first, as the connector takes it to forget
        // whatever that device registered for the app. One still waiting for its key holds every
        // slot at the host, as the key it takes is the one each would register.
        if ((sent.containsKey(host) && misses.counts(host) == null) || slot in sending || slot in pending) return
        if (pending.any { (owed, removal) -> removal.body == null && hostOf(owed) == host }) return
        val send = session() ?: return
        val registration = scope.launch(start = CoroutineStart.LAZY) {
            var wentStale = false
            try {
                // The key is read, or made, off the main thread: Keystore and a file.
                val (body, missed) = withContext(io) { due(app) } ?: return@launch
                val outcome = post(missed?.let { body(body, it) } ?: body, host, send)
                lookSoon(outcome, host, node)
                when (outcome) {
                    // Not taken once its removal is owed (a Sign Out came meanwhile): its host stays out of what's wanted.
                    is Outcome.Registered -> if (slot !in pending) {
                        sent[host] = body
                        if (host !in registered) registered = registered + host
                        missed?.let { misses.clear(it, host) }
                        replied(host, outcome.push, outcome.notifies)
                    }
                    is Outcome.Refused -> log("$host refused the registration with ${outcome.status}")
                    // A connector without Pilot Light: asked again at the next look. It takes no misses, which
                    // would book the whole backlog under one day at its first registration after an update.
                    Outcome.Unsupported -> {
                        misses.forget { it == host }
                        if (host in notifying) notifying = notifying - host
                    }
                    // Not reached: asked again at the next look, which comes a minute on when the host answered the node's last ([lookSoon]).
                    null -> {}
                }
            } finally {
                sending.remove(slot)
                // Off on every way out, so one that sent nothing leaves no mark for a later send.
                wentStale = stale.remove(slot)
            }
            // What it said changed on its way: the registration as it is now goes after it.
            if (wentStale) {
                sent.remove(host)
                registerIfDue(app, node, session)
            }
        }
        sending[slot] = registration
        registration.start()
    }

    /**
     * The registration the app's connector is owed, with the app's key, made on first use, the
     * address and the app's grant if its connector last said `push` and the relay holds the
     * grant, and the copies missed since the last one, which
     * ride along and are counted once. Due once each launch and return to the front, and again
     * whenever it changes. Null while none is due.
     */
    fun due(app: WebApp): Pair<String, CopyMisses.Counts?>? {
        val host = Discovery.normalizedHost(app.host)
        val key = keys.key(host, owner = !app.isShared, create = true) ?: return null
        // A binding that won't open just now sends nothing, rather than a registration without the address.
        val to = if (host in wanted) withGrant(key, keys.binding().getOrElse { return null }) else null
        // Its grant isn't in the set the relay holds yet, as for a key just made.
        if (to == null && host in wanted && fcmAddress != null) scope.launch { syncGrants(look = true) }
        // A phone Ovenlight hasn't asked yet counts as taking the app's notifications while its
        // computer has no Pilot Light: Ovenlight asks only once Pilot Light is on, so the phone's
        // silence is our timing, not the person's no. Only without the address, so a registration
        // the computer could deliver to says off until the person allows them.
        val unasked = sdk >= 33 && isOn(app) && !notices.enabled && !preferences.getBoolean(ASKED_KEY) && host !in notifying && to == null
        if (unasked) unaskedAlerts += host else unaskedAlerts -= host
        val body = body(keys.publicKey(key), to, alerts = alerts(app) || unasked, sleep = !app.isShared && sleep())
        val missed = misses.counts(host)
        return (body to missed).takeIf { sent[host] != body || missed != null }
    }

    /** The app's notifications show: not turned off in its menu, and Android shows them, on its channel too. */
    fun alerts(app: WebApp): Boolean = isOn(app) && notices.enabled && notices.allows(PushChannels.app(app.host))

    /** The Offline Alert shows: Android shows notifications, on its channel too. Sent only to the phone's own apps, since only an owner has it. */
    fun sleep(): Boolean = notices.enabled && notices.allows(PushChannels.COMPUTERS)

    fun isOn(app: WebApp): Boolean = isOn(app.host)

    /** As a message names its app: its host. */
    fun isOn(host: String): Boolean = Discovery.normalizedHost(host) !in off

    /**
     * The app's computer said it has Pilot Light at its last answer to this phone's
     * registration: only then is the mailbox asked for the app's copy, since a computer without
     * it keeps none there, and each ask would tell the relay this phone's address and when its
     * computer is down.
     */
    fun hasPilotLight(host: String): Boolean = Discovery.normalizedHost(host) in notifying

    /** The app's menu has its Notifications switch only while its computer has Pilot Light: without it, nothing comes. Its choice is kept meanwhile. */
    fun showsSwitch(app: WebApp): Boolean = app.hasConnector && hasPilotLight(app.host)

    /** The app's menu: turns its notifications on or off for this phone, and tells its connector now if it can, else the next time it answers. */
    fun setOn(on: Boolean, app: WebApp) {
        val host = Discovery.normalizedHost(app.host)
        off = if (on) off - host else off + host
        sent.remove(host)
        outOfDate(host)
        nodes.node(app)?.let { registerIfDue(app, it) }
    }

    /**
     * A connector's reply: whether it has something to send this phone (`push`), and whether the
     * app can send it notifications (`notifies`). Firebase starts at the first that has
     * something to send, and its registration goes once none has. A change of `push` registers
     * the app again at once, with the address or without it.
     */
    internal fun replied(host: String, push: Boolean, notifies: Boolean = false) {
        val host = Discovery.normalizedHost(host)
        val body = sent[host].orEmpty()
        val changer = changedBy[host]
        // A first `notifies` to a registration that said `alerts` only because Ovenlight hasn't asked yet ([due]) may say
        // `push` for that alone, and the next registration, to a computer now known to have Pilot Light, says off. So this
        // reply's `push` isn't followed: that registration goes at once, and its reply is the one followed.
        val recount = notifies && host in unaskedAlerts
        val push = when {
            recount -> host in wanted
            push == (host in wanted) -> push.also { changedBy.remove(host) }
            // Not changed back by a reply to the same registration with or without the address ([changedBy]).
            changer != null && changer != body && unaddressed(changer) == unaddressed(body) -> !push
            else -> push.also { changedBy[host] = body }
        }
        val granted = host in wanted || host in notifying
        // A grant new to the set goes with the address once the relay holds it (see [kept]).
        if (recount || fcmAddress != null && push != (host in wanted) && (!push || granted)) {
            sent.remove(host)
            outOfDate(host)
        }
        wanted = if (push) wanted + host else wanted - host
        notifying = if (notifies) notifying + host else notifying - host
        if (granted != (push || notifies)) updateGrants()
        followWanted()
        if (notifies) onNotifies()
    }

    /** A registration without its address and grant. */
    private fun unaddressed(body: String): String =
        runCatching { (json.parseToJsonElement(body) as? JsonObject)?.let { JsonObject(it - "to" - "grant").toString() } }.getOrNull() ?: body

    /**
     * Firebase gave a new address, or the one a start stopped waiting for while a connector
     * still wants one: every app registers again, each whose connector said `push` with it.
     */
    fun addressChanged(new: String) {
        if (fcmAddress == new) return
        if (fcmAddress == null && (changingAddress || !wantsAddress)) return
        fcmAddress = new
        deleteOwed = true
        registerAgain()
        onAddress()
    }

    /**
     * The app to name when Ovenlight asks for notifications, or null when it shouldn't ask: on
     * Android 13 and later ([sdk]) while they're off, once, and only once a connector's reply
     * said its app can send this phone notifications, on a phone where Firebase can run.
     */
    fun askFor(apps: List<WebApp>, sdk: Int): WebApp? {
        if (sdk < 33 || notices.enabled || !address.available || preferences.getBoolean(ASKED_KEY)) return null
        val hosts = notifying
        return apps.firstOrNull { it.hasConnector && Discovery.normalizedHost(it.host) in hosts }
    }

    /**
     * Shows Ovenlight's line once [whenClear] runs, if it should still ask then: Android's own
     * question, after a purchase say, may have been asked meanwhile, or notifications allowed.
     */
    fun askWhenClear(apps: () -> List<WebApp>, sdk: Int, whenClear: (() -> Unit) -> Unit, show: (WebApp) -> Unit) {
        askFor(apps(), sdk) ?: return
        whenClear { askFor(apps(), sdk)?.let(show) }
    }

    /** Ovenlight asked: it never asks again, as Android shows its own question twice at most. */
    fun asked() = preferences.putBoolean(ASKED_KEY, true)

    /**
     * Starts Firebase when a connector has something to send and there's no address yet, and
     * deletes Firebase's registration when none has and a deletion is owed. A start that gives
     * no address in time takes the one Firebase hands over later ([addressChanged]), and a start
     * or deletion that doesn't go through is tried again after the next return to the front
     * ([failed]), a deletion also by [retryDelete]. With an address held, Firebase registers
     * again once after each return ([refreshDue]): it answers from its own store unless its
     * registration is a week old or the app updated, and a new address replaces the old.
     */
    private fun followWanted() {
        val want = wantsAddress
        val due = if (want) fcmAddress == null || refreshDue else fcmAddress != null || deleteOwed
        if (changingAddress || !due || want == failed) return
        // Google Play services missing, or away while it updates: a start waits for the next reply, and an address here stays.
        if (want && !address.available) return
        changingAddress = true
        if (want) refreshDue = false
        val before = fcmAddress
        scope.launch {
            try {
                if (want) {
                    // Firebase keeps what a start makes, whether or not it gives an address.
                    deleteOwed = true
                    address.register()?.let { fcmAddress = it }
                } else {
                    // No registration goes out with it from here on, whatever Google answers.
                    fcmAddress = null
                    if (address.delete()) deleteOwed = false
                }
            } finally {
                changingAddress = false
            }
            failed = want.takeIf { if (want) fcmAddress == null else deleteOwed }
            when {
                failed != null -> {}
                !want -> log("notifications: Firebase's registration deleted")
                before == null -> log("notifications: Firebase started")
                fcmAddress != before -> log("notifications: Firebase's refresh gave a new address")
            }
            if (fcmAddress != before) {
                registerAgain()
                if (want) onAddress()
            }
            // A reply that came meanwhile.
            followWanted()
        }
    }

    /**
     * Tries again a deletion Google didn't confirm, at each launch and when the network comes
     * back, while no connector wants an address, starting nothing else.
     */
    fun retryDelete() {
        if (wantsAddress) return
        if (failed == false) failed = null
        followWanted()
    }

    /** Brings the relay up to date with this phone ([syncGrants]). */
    fun updateGrants() {
        scope.launch { syncGrants() }
    }

    /**
     * Brings the relay up to date with this phone: true once it holds the grant set as it is now
     * for this phone's address. Nothing goes while the binding or a key won't open, as a set
     * read without them would be smaller than it is.
     *
     * An address this phone no longer has is retired with its secret, and so is one whose set is
     * left with no grant, so a phone with no Pilot Light computer holds no row. Each is deleted
     * at the relay once after each return to the front, and at once, until it gets through.
     * Unbound, the address is claimed once after each return, and only once the set holds a
     * grant, so a phone with no Pilot Light computer never tells the relay its address. A
     * challenge still fresh is answered again instead. Bound, the set goes when it changed since
     * the relay last confirmed it, or when that was over 300 days ago. A 409 goes again above the
     * seq the relay answers, and a 401 says the relay holds no binding for this secret: each app
     * registers again without the address, and the address is claimed again. A set the relay
     * refuses otherwise, as with a 429, waits out each [look] for a registration until the next
     * change or return to the front. A [challenge] the relay pushed while bound makes the set go
     * now, and a 401 answers it instead of claiming ([answerClaim]).
     */
    suspend fun syncGrants(look: Boolean = false, challenge: String? = null): Boolean = relayCalls.withLock {
        val address = fcmAddress
        var binding = withContext(io) { keys.binding() }.getOrElse { return@withLock false } ?: PushKeys.Binding(address)
        val granted = grantKeys() ?: return@withLock false
        if (binding.to != address || (binding.secret != null && granted.isEmpty())) {
            val retiring = binding.to?.let { to -> binding.secret?.let { PushKeys.Retired(to, it) } }
            binding = PushKeys.Binding(address, retired = binding.retired + listOfNotNull(retiring))
            if (!withContext(io) { keys.bind(binding) }) return@withLock false
            // Its row goes now, and a grant that comes back claims at once, as a purchase in the same front.
            deleteDue = true
            claimDue = true
        }
        if (deleteDue && binding.retired.isNotEmpty()) {
            deleteDue = false
            // The relay answers 204 to every DELETE it takes, whether or not the secret matched: any other answer may be an edge's in front of it.
            val left = binding.retired.filter { retired ->
                relayCall("DELETE", JsonObject(mapOf("to" to PushRegistration.to(retired.to), "secret" to JsonPrimitive(retired.secret))))?.status != 204
            }
            if (left != binding.retired) binding = binding.copy(retired = left).also { withContext(io) { keys.bind(it) } }
        }
        if (address == null) return@withLock false
        val secret = binding.secret ?: run {
            if (!claimDue || granted.isEmpty()) return@withLock false
            claimDue = false
            val fresh = binding.challenge?.takeIf { now().toEpochMilli() - binding.challenged <= CHALLENGE_LIFE.inWholeMilliseconds }
            if (fresh == null) {
                claim(address)
                return@withLock false
            }
            val newSecret = newSecret()
            return@withLock answer(binding, fresh, newSecret, grants(granted, newSecret))
        }
        val grants = grants(granted, secret)
        val hashes = grants.map { it.second }
        if (challenge == null && binding.grants == hashes && now().toEpochMilli() - binding.confirmed <= PUT_AGAIN.inWholeMilliseconds) return@withLock true
        if (look && hashes == refused) return@withLock false
        var seq = binding.seq + 1
        repeat(PUT_TRIES) {
            val proof = listOfNotNull("secret" to JsonPrimitive(secret), binding.ticket?.let { "ticket" to JsonPrimitive(it) })
            val answer = relayCall("PUT", put(address, seq, grants, *proof.toTypedArray()))
            when (answer?.status) {
                200 -> {
                    refused = null
                    return@withLock kept(binding.copy(seq = seq(answer) ?: seq, grants = hashes, confirmed = now().toEpochMilli(), ticket = ticket(answer)), grants, binding.grants)
                }
                409 -> {
                    val held = seq(answer) ?: run {
                        refused = hashes
                        return@withLock false
                    }
                    binding = binding.copy(seq = held).also { withContext(io) { keys.bind(it) } }
                    seq = held + 1
                }
                401 -> {
                    // The relay's challenge binds the address again before any computer hears it went.
                    if (challenge != null) {
                        val newSecret = newSecret()
                        if (answer(binding, challenge, newSecret, grants(granted, newSecret), rebinding = true)) return@withLock true
                    }
                    withContext(io) { keys.bind(PushKeys.Binding(address, retired = binding.retired)) }
                    sendAgain(wanted)
                    claim(address)
                    return@withLock false
                }
                null -> return@withLock false
                else -> {
                    refused = hashes
                    return@withLock false
                }
            }
        }
        false
    }

    /**
     * The relay's challenge for a claim of this phone's address, whenever it comes, in the
     * background too: answered while the address is unbound here and the set holds a grant.
     * While bound, it says the relay found the address unbound, as when it lost the row: the set
     * goes at once, and a 401 answers the challenge, held only in memory until then
     * ([syncGrants]). Not while the binding or a key won't open: the next return to the front
     * claims again.
     */
    suspend fun answerClaim(challenge: String) {
        // Read before the lock, which that PUT holds until it's answered. Only while bound, as on
        // the iPhone: unbound, as when a refused answer claims again, the challenge is answered.
        if (healing && withContext(io) { keys.binding() }.getOrNull()?.secret != null) return
        relayCalls.withLock {
            val address = fcmAddress ?: return
            val binding = withContext(io) { keys.binding() }.getOrElse { return } ?: PushKeys.Binding(address)
            if (binding.to != address) return
            val granted = grantKeys()?.takeIf { it.isNotEmpty() } ?: return
            if (binding.secret != null) {
                if (healing) return
                healing = true
            } else {
                val secret = newSecret()
                answer(binding.copy(challenge = challenge, challenged = now().toEpochMilli()), challenge, secret, grants(granted, secret))
                return
            }
        }
        try {
            syncGrants(challenge = challenge)
        } finally {
            healing = false
        }
    }

    /**
     * Answers [challenge] for the unbound [binding] with the new [secret] and [grants], hashed
     * with it. The challenge is kept first, so one whose answer doesn't get through is answered
     * again (see [syncGrants]). One the relay no longer takes (401) claims again. [rebinding]: for
     * the bound [binding] whose PUT the relay refused, which a failure leaves to [syncGrants].
     */
    private suspend fun answer(binding: PushKeys.Binding, challenge: String, secret: String, grants: List<Pair<String, String>>, rebinding: Boolean = false): Boolean {
        val address = binding.to ?: return false
        if (!rebinding) withContext(io) { keys.bind(binding) }
        val answer = relayCall("PUT", put(address, 1, grants, "c" to JsonPrimitive(challenge), "newSecret" to JsonPrimitive(secret)))
        when (answer?.status) {
            200 -> {
                val bound = binding.copy(secret = secret, seq = seq(answer) ?: 1, grants = grants.map { it.second }, confirmed = now().toEpochMilli(), challenge = null, ticket = ticket(answer))
                // Rebound, each registration is as it was: the address and grants are the same.
                if (!kept(bound, grants, before = if (rebinding) bound.grants else emptyList())) {
                    // Its secret is lost: the next return claims afresh, and what it retired is still deleted.
                    withContext(io) { keys.bind(binding.copy(challenge = null)) }
                    return false
                }
                // The test after a purchase waits for a binding.
                if (!rebinding) onAddress()
                return true
            }
            401 -> if (!rebinding) {
                withContext(io) { keys.bind(binding.copy(challenge = null)) }
                claim(address)
            }
        }
        return false
    }

    /**
     * This phone's address and [key]'s grant, once the relay holds the grant set as it is now,
     * put first if it changed: null while it doesn't. The test after a purchase waits for it, as
     * the relay sends only to a grant it holds.
     */
    suspend fun confirmed(key: ByteArray): Pair<String, String>? = if (syncGrants()) withContext(io) { withGrant(key, keys.binding().getOrNull()) } else null

    /** This phone's address and [key]'s grant, while the set the relay last confirmed in [binding] for that address holds the grant. */
    private fun withGrant(key: ByteArray, binding: PushKeys.Binding?): Pair<String, String>? {
        val address = fcmAddress ?: return null
        if (binding?.to != address) return null
        val secret = binding.secret ?: return null
        return (address to grant(key)).takeIf { grantHash(key, secret) in binding.grants }
    }

    /**
     * The keys whose grants the relay should hold: each app's whose connector last said it has
     * Pilot Light or something to send this phone, as one that only takes copies does for its
     * wakes, and the self key, for the test after a purchase. Null while one won't open just now.
     */
    private suspend fun grantKeys(): List<PushKeys.AppKey>? = withContext(io) { keys.keysOf(wanted + notifying + PushKeys.SELF_HOST) }

    /**
     * The grant hashes of [keys], made with this phone's [secret], with their hosts, in order.
     * The relay takes 64 at most, and the self key's is always one.
     */
    private fun grants(keys: List<PushKeys.AppKey>, secret: String): List<Pair<String, String>> {
        val (own, apps) = keys.map { it.host to grantHash(it.key, secret) }.partition { it.first == PushKeys.SELF_HOST }
        return (own + apps.sortedBy { it.second }).take(MAX_GRANTS).sortedBy { it.second }
    }

    /**
     * The relay confirmed [binding], made from [grants]: it's kept, and each app whose grant
     * wasn't in the set [before] registers again, now with the address and its grant. False
     * when it couldn't be kept.
     */
    private suspend fun kept(binding: PushKeys.Binding, grants: List<Pair<String, String>>, before: List<String>): Boolean {
        if (!withContext(io) { keys.bind(binding) }) return false
        sendAgain(grants.filter { it.second !in before }.map { it.first })
        return true
    }

    /** Each app of [hosts] registers again, with the address or without it as the binding now says. */
    private fun sendAgain(hosts: Collection<String>) {
        for (host in hosts) {
            sent.remove(host)
            outOfDate(host)
        }
        if (hosts.isNotEmpty()) registerAll()
    }

    /** Asks the relay to push [address] a challenge ([answerClaim]), as once after each return to the front. */
    private suspend fun claim(address: String) {
        claimDue = false
        relayCall("POST", JsonObject(mapOf("to" to PushRegistration.to(address))), path = "v1/phone/claim")
    }

    private suspend fun relayCall(method: String, body: JsonObject, path: String = "v1/phone"): FetchResponse? = fetchOrNull {
        relaySession(Request.Builder().url("$relay$path").method(method, body.toString().toRequestBody("application/json".toMediaType())).build())
    }

    /** The channels [PushChannels.of] wants for [apps] and the free month this phone bought, if any; the rest go. */
    private fun makeChannels(apps: List<WebApp>) {
        val wantedChannels = PushChannels.of(apps, freeMonth = preferences.getString(PilotLightStore.FREE_MONTH_KEY) != null)
        if (wantedChannels == channels) return
        for ((id, channel) in wantedChannels) notices.makeChannel(id, channel)
        // A list that didn't load would take every channel, and the notifications on it, with it.
        if (!appsReadInFull()) return
        channels = wantedChannels
        for (id in notices.channels() - wantedChannels.keys) notices.removeChannel(id)
    }

    /**
     * An app removed from Ovenlight, [apps] those left. Its key goes, unless another app at its
     * host keeps it, so nothing its connector still seals opens here, and its connector is told
     * to forget this phone for it, now or each time Ovenlight looks until it can be: a computer
     * asleep when the app goes would otherwise go on sealing copies for a key that's gone. With
     * [send] false it only owes the removal, as a Sign Out does ([ownerSigningOut]). Its grant
     * leaves the set the relay holds.
     */
    suspend fun forget(app: WebApp, apps: List<WebApp>, send: Boolean = true): List<Job> {
        val host = Discovery.normalizedHost(app.host)
        if (apps.any { Discovery.normalizedHost(it.host) == host }) return emptyList()
        forgetPage(host, true)
        val through = app.membershipID
        val sends = forget(host, telling = app.hasConnector, through = through, send = send)
        // Its grant leaves the relay now, with its computer asleep or not. A Sign Out puts the set once, for all its apps.
        if (send) updateGrants()
        if (through != null && !owes(through)) onRemovalSettled()
        return sends
    }

    /**
     * Sign Out, before the owner's node logs out: [gone], the apps found on the owner's
     * computers, are forgotten, and each removal owed through that node gets one try, after the
     * registration on its way at its slot if there is one, or is the removal on its way there,
     * all at once and all within [removalsWaitMillis], since nothing sends them once the node
     * has logged out. A node still coming up (as one started for a Sign Out finished at launch)
     * spends that wait coming up. One still owed then stays owed, for a later sign-in to the
     * same tailnet.
     * The smaller grant set goes to the relay inside the same wait.
     */
    suspend fun ownerSigningOut(gone: List<WebApp>) {
        // Taken before the forgets suspend, so a removal that ends during them is still the one try.
        val onItsWay = removing.toSet()
        val left = apps() - gone.toSet()
        for (app in gone) forget(app, left, send = false)
        val owed = pending.filterValues { it.membershipID == null }.keys
        withTimeoutOrNull(removalsWaitMillis) {
            launch { syncGrants() }
            for (slot in owed) {
                // A removal already on its way is the slot's one try.
                val tried = slot in onItsWay || slot in removing
                launch {
                    sending[slot]?.join()
                    if (tried) return@launch
                    if (pending[slot]?.body != null) nodes.owner.state.first { !it.isBusy }
                    pending[slot]?.let { sendOwed(slot, it) }?.join()
                }
            }
        }
    }

    /**
     * A claim landed for [app], already here: a new key takes its key's place, inside [wipe], which
     * deletes the copies the old key brought first (MailboxRefresh.wipe), and its next
     * registration, due at once, sends it to its connector. What was sealed to the old key opens
     * nowhere, and its slot in the mailbox is never asked again. The set with the new grant is
     * put, so the relay's row stays. While no new key can be kept, the old one still goes, as does
     * a saved one that won't open, even just now. An app with no key yet makes its first as its
     * registration comes due, and wipes nothing. [dropping]: the key goes with no new one, and the
     * host's copies are no longer asked for, until its computer answers again ([NodePins]).
     * Whether [wipe] ran: when it didn't, a caller whose host's copies go either way wipes them
     * itself, so one wipe always runs, and only one.
     */
    suspend fun renew(app: WebApp, dropping: Boolean = false, wipe: suspend (rekey: suspend () -> Unit) -> Unit): Boolean {
        val host = Discovery.normalizedHost(app.host)
        val keyed = withContext(io) { keys.has(host) }
        if (keyed) {
            wipe { withContext(io) { if (dropping || keys.replace(host, owner = !app.isShared) == null) keys.delete(host) } }
            // Sealed to the old key, they'd open nothing, and a page trusted under it waits no longer.
            notices.removeShown(host)
            forgetPage(host, false)
            if (dropping && host in notifying) notifying = notifying - host
        }
        // The key the removed device registered is gone, and the new one is owed its removal.
        devicesRemoved.removeAll { hostOf(it) == host }
        sent.remove(host)
        outOfDate(host)
        updateGrants()
        return keyed
    }

    /** The app node each key here was made for ([NodePins]), saved. */
    private var nodePins: Map<String, NodePins.Pin>
        get() = preferences.getString(PINS_KEY)?.let { runCatching { json.decodeFromString<Map<String, NodePins.Pin>>(it) }.getOrNull() }.orEmpty()
            // Absent since before 1970, which no clock that saved one reads, wraps the hold's sum: it reads as long gone.
            .mapValues { (_, pin) -> pin.copy(absentSince = pin.absentSince?.coerceAtLeast(0)) }
        set(value) = preferences.putString(PINS_KEY, json.encodeToString(value))

    /** Hosts whose renewal or drop is under way or waits its turn ([followNodes]): no read judges them, and no tap opens their page, until it ends. */
    private val following = mutableSetOf<String>()

    /** The latest tap's count ([openTap]). */
    private var latestTap = 0

    /**
     * A read of the node [apps] go through, against the node each of their hosts was pinned to
     * ([NodePins]): a host listed under another node goes through [nodeChanged], and a key whose
     * node has been gone the hold goes, its copies through [wipe]. The pages at every changed host
     * close at the read ([closePages]), not at the host's turn. The hosts a tap may open the page
     * of.
     */
    suspend fun followNodes(status: TailnetStatus, apps: List<WebApp>, wipe: suspend (WebApp, rekey: suspend () -> Unit) -> Unit): Set<String> {
        // What was sent stands for the node it went through, by whose StableID the connector keys this phone's
        // registration: one back under a new ID registers again now, or once the send on its way is done, as a node
        // that stays ready may have no look due. Not at the first read after a launch.
        val self = status.selfNode?.id.orEmpty()
        if (self.isNotEmpty()) {
            val moved = apps.filter { app -> selves.put(slot(Discovery.normalizedHost(app.host), app.membershipID), self).let { it != null && it != self } }
                .map { Discovery.normalizedHost(it.host) }
            for (host in moved) {
                sent.remove(host)
                changedBy.remove(host)
                outOfDate(host)
            }
            if (moved.isNotEmpty()) registerAll()
        }
        val hosts = apps.map { Discovery.normalizedHost(it.host) }.toSet()
        val keyed = withContext(io) { hosts.filter(keys::has).toSet() }
        val saved = nodePins
        val pins = NodePins(saved.toMutableMap())
        // Past the hop, with each host given a verdict taken at once, so no other read renews a host this one will.
        val (seen, verdicts) = pins.read(status, hosts - following, keyed, now().toEpochMilli())
        if (pins.pins != saved) nodePins = pins.pins
        val waiting = verdicts.keys.toMutableSet()
        following += waiting
        // And each changed host's loads wait from the read on, not from its turn.
        val changed = verdicts.filterValues { it is NodePins.Verdict.Replaced }.keys.toSet()
        for (host in changed) changing[host] = CompletableDeferred()
        if (changed.isNotEmpty()) closePages(changed)
        try {
            for ((host, verdict) in verdicts) {
                waiting -= host
                val app = apps.first { Discovery.normalizedHost(it.host) == host }
                if (verdict is NodePins.Verdict.Replaced) {
                    change(app, verdict.id, wipe)
                    continue
                }
                try {
                    if (!renew(app, dropping = true) { wipe(app, it) }) wipe(app) {}
                } finally {
                    following -= host
                }
                // Only now, so a drop cut short (a poll cancelled, say) comes again.
                nodePins = nodePins - host
            }
        } finally {
            // Those a cancellation kept from their turn.
            following -= waiting
            for (host in waiting) changing.remove(host)?.complete(Unit)
        }
        // Listed under the node pinned, with no hold running, and kept as it was.
        return seen.filter { pins.pins[it]?.id != null && pins.pins[it]?.absentSince == null && it !in verdicts && it !in following }.toSet()
    }

    /**
     * [app]'s host is served by another app node than the one it was pinned to: listed under [id]
     * ([followNodes]), or unknown, as a tapped page's node answers it's another ([id] null, and
     * the next read pins the host at first sight). What the phone kept from the old node goes in
     * [wipe], which closes every page at the host first, and its key, if it has one, is made anew
     * inside it ([renew]). Until then no tap opens a page at the host, and no page loads from it
     * ([afterNodeChange]).
     */
    suspend fun nodeChanged(app: WebApp, id: String?, wipe: suspend (WebApp, rekey: suspend () -> Unit) -> Unit) {
        val host = Discovery.normalizedHost(app.host)
        // One under way, or waiting its turn, does it all.
        changing[host]?.let { return it.await() }
        changing[host] = CompletableDeferred()
        following += host
        change(app, id, wipe)
    }

    private suspend fun change(app: WebApp, id: String?, wipe: suspend (WebApp, rekey: suspend () -> Unit) -> Unit) {
        val host = Discovery.normalizedHost(app.host)
        try {
            // A host with no key is wiped and nothing more, kept from renew's bookkeeping, and one
            // whose key goes before renew reads it is wiped all the same.
            val keyed = withContext(io) { keys.has(host) }
            if (!keyed || !renew(app) { wipe(app, it) }) wipe(app) {}
            // Only now, so a change cut short (a poll cancelled, say) comes again.
            nodePins = if (id != null) nodePins + (host to NodePins.Pin(id)) else nodePins - host
        } finally {
            following -= host
            changing.remove(host)?.complete(Unit)
        }
    }

    /** Each host whose [nodeChanged] is under way or waits its turn, and its end. */
    private val changing = mutableMapOf<String, CompletableDeferred<Unit>>()

    /** Waits out a change of [host]'s node under way ([nodeChanged]): no page loads from the new node while the old one's data is still kept. */
    suspend fun afterNodeChange(host: String) {
        changing[Discovery.normalizedHost(host)]?.await()
    }

    /** The app node [host] is pinned to ([NodePins]), by its stable ID, as a notification is posted and tapped. */
    fun pinnedNode(host: String): String? = nodePins[Discovery.normalizedHost(host)]?.id

    /**
     * A tapped notification's app opens at the page its sealed message names only for the app node
     * it was posted for ([node], the host's pin then), still the host's pin, with no change of the
     * host's node under way, and once the message still opens ([target], with the keys of that
     * moment). Its page then loads only from that node (AppPage.open). Else at its start page, and
     * not at all once a later tap came. An Offline Alert or its all-clear opens [pilotLight] instead.
     */
    suspend fun openTap(
        target: suspend () -> PushRendering.TapTarget?,
        node: String?,
        pilotLight: () -> Unit = {},
        opening: (host: String, path: String?, node: String?) -> Unit,
    ) {
        val tap = ++latestTap
        val found = target() ?: return
        if (found !is PushRendering.TapTarget.App) {
            if (tap == latestTap) pilotLight()
            return
        }
        val (host, path) = found
        val pinned = node?.takeIf { it == pinnedNode(host) && Discovery.normalizedHost(host) !in following }
        if (tap == latestTap) opening(host, path.takeIf { pinned != null }, pinned)
    }

    /** What's on its way to [host] says something out of date: it goes again once it's done. */
    private fun outOfDate(host: String) {
        stale += sending.keys.filter { hostOf(it) == host }
    }

    /**
     * Forgets, as [forget] does, each key whose app is gone, as one a removal cut short leaves. A
     * guest's key is told through the membership of its network, if one is left.
     */
    suspend fun sweep(keeping: List<WebApp>, memberships: List<Membership>) {
        val hosts = keeping.map { Discovery.normalizedHost(it.host) }.toSet()
        for (key in withContext(io) { keys.all() }) {
            if (key.host in hosts || key.host == PushKeys.SELF_HOST) continue
            val membership = memberships.firstOrNull { it.networkDomain == InviteLink.networkDomain(key.host) }
            forget(key.host, telling = key.owner || membership != null, through = if (key.owner) null else membership?.id, key = key.key)
        }
        // A host can have misses, or a reply, and no key left.
        misses.forget { it !in hosts }
        if (notifying.any { it !in hosts }) notifying = notifying.filter { it in hosts }.toSet()
        if (wanted.any { it !in hosts }) {
            wanted = wanted.filter { it in hosts }.toSet()
            followWanted()
        }
        updateGrants()
    }

    /**
     * [telling]: its connector has this phone's registration, which goes through the
     * membership's node, or the owner's for null. [key]: the app's, when it's been read. The
     * removal is owed before the key is read, so a read that fails leaves both for a later try
     * ([queueOwed]). The keys' file is read and written off the main thread, as Keystore opens
     * each key.
     */
    private suspend fun forget(host: String, telling: Boolean, through: String?, key: ByteArray? = null, send: Boolean = true): List<Job> {
        sent.remove(host)
        changedBy.remove(host)
        // An app added at the host later starts with none of these, a hold its key's node left included ([NodePins]).
        misses.forget { it == host }
        if (host in nodePins) nodePins = nodePins - host
        if (host in off) off = off - host
        if (host in notifying) notifying = notifying - host
        if (host in wanted) {
            wanted = wanted - host
            followWanted()
        }
        notices.removeChannel(PushChannels.app(host))
        channels = null
        val slot = slot(host, through)
        // A device the owner removed is owed none.
        val owes = telling && !devicesRemoved.remove(slot)
        if (owes && slot !in pending) pending = pending + (slot to Pending(null, through, now().toEpochMilli(), registered = host in registered))
        if (host in registered) registered = registered - host
        if (!owes) {
            withContext(io) { keys.delete(host) }
            return emptyList()
        }
        // Until the keys read again, the relay may still let its computer reach this phone.
        val entry = queued(slot, key) ?: return emptyList()
        // Only its own removal: one try each, the others' are theirs.
        return if (send) listOfNotNull(sendOwed(slot, entry)) else emptyList()
    }

    /**
     * The removal owed at [slot] made from its host's [key], read now unless given, and then the
     * key deleted, since the removal names it. Null while the key won't open just now, which
     * leaves both for the next try, and once a key that's gone or broken leaves nothing to tell.
     * One made already stands, as its connector has taken no registration since ([registerIfDue]).
     */
    private suspend fun queued(slot: String, key: ByteArray? = null): Pending? {
        val host = hostOf(slot)
        val found = if (pending[slot]?.body != null) null else key ?: (withContext(io) { keys.keysOf(setOf(host)) } ?: return null).firstOrNull()?.key
        // Read again after the key: another try may have made it meanwhile, and deleted the key.
        val owed = pending[slot]
        val entry = owed?.takeIf { it.body != null } ?: found?.let { owed?.let { Pending(removal(keys.publicKey(found)), it.membershipID, it.since, it.registered) } }
        pending = if (entry == null) pending - slot else pending + (slot to entry)
        withContext(io) { keys.delete(host) }
        return entry
    }

    /**
     * Makes each removal owed while its key wouldn't open ([forget]), now that it may, at each
     * return to the front and each look: the smaller set goes to the relay, the removal is sent
     * as [retryPending] sends it, and the key goes.
     */
    private fun queueOwed(): List<Job> = pending.filterValues { it.body == null }.map { (slot, owed) ->
        scope.launch {
            val entry = queued(slot)
            if (entry == null) {
                if (slot !in pending && owed.membershipID != null) onRemovalSettled()
                return@launch
            }
            updateGrants()
            if (owed.membershipID == null && nodes.ownerSignOutPending) return@launch
            sendOwed(slot, entry)?.join()
        }
    }

    /**
     * Sends each removal still owed, through the node that reaches its computer, once its key
     * reads ([queueOwed]). One is done once the connector answers ([removalAnswered]), and given
     * up on after 30 days, or once its membership has gone. A membership left keeps its node
     * until then (GuestManager.collectOrphans), but one whose device the owner removed owes
     * nothing ([deviceRemoved]). Returns the sends it started. While a Sign Out is marked the
     * owner's are left to it, which tries each once ([ownerSigningOut]).
     */
    fun retryPending(): List<Job> = queueOwed() + pending.mapNotNull { (slot, owed) ->
        if (owed.membershipID == null && nodes.ownerSignOutPending) null else sendOwed(slot, owed)
    }

    /** [retryPending] for one slot: its send, or null when none started, as while its key hasn't read ([queueOwed]). */
    private fun sendOwed(slot: String, owed: Pending): Job? {
        val body = owed.body ?: return null
        if (slot in sending) return null
        val node = if (owed.membershipID == null) nodes.owner else nodes.guestNode(owed.membershipID)
        if (node == null || now().toEpochMilli() - owed.since >= PENDING_FOR.inWholeMilliseconds) {
            settle(slot)
            return null
        }
        if (node.state.value != NodeState.Ready) return null
        val session = node.makeSession(TIMEOUT) ?: return null
        val removal = scope.launch(start = CoroutineStart.LAZY) {
            val outcome = try {
                post(body, hostOf(slot), session)
            } finally {
                sending.remove(slot)
                removing.remove(slot)
                // A removal says nothing out of date: a mark it took on its way is no later registration's.
                stale.remove(slot)
            }
            lookSoon(outcome, hostOf(slot), node)
            if (removalAnswered(outcome, owed)) settle(slot)
        }
        sending[slot] = removal
        removing += slot
        removal.start()
        return removal
    }

    /**
     * Whether a removal's answer is the last: any but one worth another try ([mayGoAgain]). Through
     * the owner's node an answer without Pilot Light from a computer that took this phone's
     * registration isn't either: it may have been rolled back to a connector without Pilot Light,
     * which its next update brings back with the registration. A guest's node, which stays while
     * one is owed, isn't kept for that.
     */
    private fun removalAnswered(outcome: Outcome?, owed: Pending): Boolean = when {
        mayGoAgain(outcome) -> false
        outcome == Outcome.Unsupported -> owed.membershipID != null || !owed.registered
        else -> true
    }

    /**
     * A send through [node] whose answer may go again ([mayGoAgain]) brings the node's next look,
     * which sends it again, when [host] answered the node's last. A computer that didn't is looked at
     * on its own schedule. A send cut short never gets here: [post] rethrows its cancellation. It has
     * no cap: a computer that keeps failing is looked at no more often than one that misses a look,
     * a minute on ([Discovery.lookAgain]).
     */
    private fun lookSoon(outcome: Outcome?, host: String, node: MembershipNode?) {
        if (node != null && mayGoAgain(outcome) && node.answers.value?.get(host) == true) node.lookSoon()
    }

    /**
     * The [slot]s registered through a device the owner removed (see [deviceRemoved]): each
     * excuses its host's next removal through that membership, and only that one, so an app
     * registered once the membership joins again is owed its removal.
     */
    private val devicesRemoved = mutableSetOf<String>()

    /** Whether a removal is still owed through a guest membership's node, which keeps it. */
    fun owes(membershipID: String): Boolean = pending.values.any { it.membershipID == membershipID }

    /**
     * The owner removed this phone's device from a guest membership, and their connector forgot
     * this phone with it. Every removal owed through it is dropped unsent, and its apps' removals
     * queue none from now on, so the membership logs out at once: its node could never send them.
     */
    fun deviceRemoved(membershipID: String) {
        devicesRemoved += apps().filter { it.membershipID == membershipID }.map { slot(Discovery.normalizedHost(it.host), membershipID) }
        val owed = pending
        if (owed.values.any { it.membershipID == membershipID }) pending = owed.filterValues { it.membershipID != membershipID }
    }

    private fun settle(slot: String) {
        val through = pending[slot]?.membershipID
        pending = pending - slot
        if (through != null) onRemovalSettled()
    }

    sealed interface Outcome {
        /** [push]: the connector has something to send this phone, so an address would be used. [notifies]: the app can send it notifications. */
        data class Registered(val push: Boolean = false, val notifies: Boolean = false) : Outcome

        data object Unsupported : Outcome

        data class Refused(val status: Int, val error: ConnectorError? = null) : Outcome
    }

    /**
     * A removal owed to a removed app's connector, its [body] (null until its key reads), the
     * guest membership whose node reaches it (null for the owner's own), when, in epoch
     * milliseconds, and whether that connector took this phone's registration ([registered]).
     */
    @Serializable
    class Pending(val body: String?, val membershipID: String? = null, val since: Long, val registered: Boolean = false)

    @Serializable
    private class Reply(val push: Boolean = false, val notifies: Boolean = false)

    /** The relay's answer to a PUT: the seq it holds, and the ticket for the secret it holds, of any kind so that one not a string leaves the seq ([ticket]). */
    @Serializable
    private class Seq(val seq: Long? = null, val ticket: JsonElement? = null)

    /** The removals owed, by [slot]. */
    private var pending: Map<String, Pending>
        get() = preferences.getString(PENDING_KEY)?.let { runCatching { json.decodeFromString<Map<String, Pending>>(it) }.getOrNull() }.orEmpty()
        set(value) = preferences.putString(PENDING_KEY, json.encodeToString(value))

    companion object {
        const val PENDING_KEY = "pilotLight.pendingOff"
        const val OFF_KEY = "pilotLight.off"
        const val WANTED_KEY = "pilotLight.push"
        const val NOTIFIES_KEY = "pilotLight.notifies"
        const val PINS_KEY = "pilotLight.nodePins"
        const val REGISTERED_KEY = "pilotLight.registered"
        const val ADDRESS_KEY = "pilotLight.fcmAddress"
        const val DELETE_OWED_KEY = "pilotLight.fcmDeleteOwed"
        const val ASKED_KEY = "pilotLight.asked"

        /** The seqs the relay takes: whole numbers from 0 through 2^53 - 1, so the next can't wrap. */
        val SEQS = 0L..(1L shl 53) - 1

        /** The field of the FCM data message that carries the relay's challenge (see [answerClaim]). */
        const val CLAIM_FIELD = "ovenlight-claim"

        /** The most grants the relay holds for one address. */
        private const val MAX_GRANTS = 64

        /** How many times a PUT goes, the first and each after a 409. */
        private const val PUT_TRIES = 4

        /** The longest the relay may take a challenge: to the end of the 10-minute window after its own, 10 to 20 minutes after it came. One it no longer takes is claimed afresh. */
        private val CHALLENGE_LIFE = 20.minutes

        /** How long a set the relay confirmed stands before it's put again, well inside the 400 days the relay keeps a row. */
        private val PUT_AGAIN = 300.days

        /** An installation ID, as Firebase gives one on Play services that register by it: anything else is a registration token. */
        private val installationID = Regex("[A-Za-z0-9_-]{22}")

        /** How long a removal waits for its computer before giving up on it. */
        val PENDING_FOR = 30.days

        private const val TIMEOUT = 20_000L
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * A host and the node that reaches it: the host alone for the owner's node, and with the
         * guest membership after a space for its node. A removal owed through one node holds
         * back no registration through another.
         */
        private fun slot(host: String, membershipID: String?) = if (membershipID == null) host else "$host $membershipID"

        private fun hostOf(slot: String) = slot.substringBefore(' ')

        /**
         * The app's grant: HKDF-SHA256 of its push key's 32 raw bytes, with an empty salt and the
         * info `ovenlight push grant v1`, 16 bytes in unpadded base64url. Its connector hands it
         * to the relay with each send, and only its hash ([grantHash]) goes to the relay from here.
         */
        fun grant(key: ByteArray): String = base64URL(grantBytes(key))

        /**
         * What the relay holds for the grant: the SHA-256 of the SHA-256 of its 16 bytes and the
         * SHA-256 of this phone's [secret]'s 32 bytes, in unpadded base64url. Hashed with the
         * secret, the relay's rows don't show which phones share an app, and each claim's new
         * secret makes a new set.
         */
        fun grantHash(key: ByteArray, secret: String): String = base64URL(sha256(sha256(grantBytes(key)) + sha256(Base64.getUrlDecoder().decode(secret))))

        private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

        /** A new secret for a claim: 32 random bytes in unpadded base64url. */
        private fun newSecret(): String = base64URL(ByteArray(32).also(SecureRandom()::nextBytes))

        private fun grantBytes(key: ByteArray): ByteArray {
            // HMAC pads an empty salt with zeros as it does 32 zero bytes, and one block of the expand holds 16 bytes.
            val extracted = hmac(ByteArray(32), key)
            return hmac(extracted, "ovenlight push grant v1".toByteArray() + 1.toByte()).copyOf(16)
        }

        private fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

        private fun base64URL(data: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(data)

        /** The relay's seq in its answer, taken only as the relay takes one ([SEQS]): null for none or any other. */
        private fun seq(answer: FetchResponse): Long? = reply(answer)?.seq?.takeIf { it in SEQS }

        /** The relay's ticket in its answer, taken only in its own shape, 16 bytes in base64url ([Mailbox.isName]): null for none or any other. */
        private fun ticket(answer: FetchResponse): String? =
            (reply(answer)?.ticket as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { Mailbox.isName(it) }

        private fun reply(answer: FetchResponse): Seq? = runCatching { decodeJSON(Seq.serializer(), answer.body) }.getOrNull()

        /** A PUT's body: the address, how it proves itself ([proof]: a challenge and a new secret, or the secret and the ticket held for it), the seq and the grant hashes. */
        private fun put(address: String, seq: Long, grants: List<Pair<String, String>>, vararg proof: Pair<String, JsonElement>): JsonObject =
            JsonObject(mapOf("to" to to(address), "seq" to JsonPrimitive(seq), "grants" to JsonArray(grants.map { JsonPrimitive(it.second) })) + proof)

        /**
         * Whether a send's answer is worth another try: none at all, the connector's own failure
         * (5xx), or its not knowing this phone's node yet (`unknown_caller`), as just after a join or
         * a sign-in.
         */
        fun mayGoAgain(outcome: Outcome?): Boolean =
            outcome == null || outcome is Outcome.Refused && (outcome.status >= 500 || outcome.error == ConnectorError.UnknownCaller)

        /** Posts a registration. Null when the connector couldn't be reached. */
        suspend fun post(body: String, host: String, send: Send): Outcome? {
            val answer = fetchOrNull {
                send(Request.Builder().url("https://$host/__ovenlight/push").post(body.toRequestBody("application/json".toMediaType())).build())
            } ?: return null
            return when {
                answer.status == 200 -> runCatching { decodeJSON(Reply.serializer(), answer.body) }.getOrNull()
                    .let { Outcome.Registered(push = it?.push == true, notifies = it?.notifies == true) }
                answer.status == 404 && ConnectorError(answer.header(ConnectorError.header), answer.body) == ConnectorError.NotFound -> Outcome.Unsupported
                else -> Outcome.Refused(answer.status, ConnectorError(answer.header(ConnectorError.header), answer.body))
            }
        }

        /**
         * A registration: the app's key, with this phone's FCM [address] and the app's grant when
         * there is one, the address as `fid` or `token` by its shape, and its switches. `alerts` sends the app's notifications, `wakes` the relay's wakes, which need
         * no permission, and `sleep` the computer's Offline Alert (read only from the owner). With
         * no address, its connector seals copies for this phone and sends it nothing. Keys in
         * order, so the same registration is the same bytes.
         */
        fun body(key: String, address: Pair<String, String>?, alerts: Boolean, sleep: Boolean): String {
            val fields = sortedMapOf<String, JsonElement>(
                "key" to JsonPrimitive(key), "alerts" to JsonPrimitive(alerts), "wakes" to JsonPrimitive(true), "sleep" to JsonPrimitive(sleep),
            )
            address?.let { (fcm, grant) ->
                fields["to"] = to(fcm)
                fields["grant"] = JsonPrimitive(grant)
            }
            return JsonObject(fields).toString()
        }

        /** This phone's FCM address as the relay takes it: `fid` or `token`, by its shape. */
        fun to(address: String): JsonObject {
            val field = if (installationID.matches(address)) "fid" else "token"
            return JsonObject(mapOf("fcm" to JsonObject(mapOf(field to JsonPrimitive(address)))))
        }

        /** A registration with the copies missed since the last one. */
        fun body(body: String, misses: CopyMisses.Counts): String {
            val fields = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return body
            val counts = listOf("none" to misses.none, "old" to misses.old).filter { it.second > 0 }.associate { (kind, n) -> kind to JsonPrimitive(n) }
            return JsonObject((fields + ("misses" to JsonObject(counts))).toSortedMap()).toString()
        }

        /** A removed app's: forget this phone's registration, by the key the app had. */
        fun removal(key: String): String = JsonObject(sortedMapOf("key" to JsonPrimitive(key), "remove" to JsonPrimitive(true))).toString()
    }
}

/**
 * The openings, per app host, where a copy would have stepped in for an app whose computer
 * couldn't be reached, but there was none (`none`: no copy, or none with its start page) or
 * only one older than a day (`old`). Each registration takes them to the app's connector, which
 * tells the owner, and a 200 clears what it took. Pages count on the main thread and
 * registrations read off it, so each change holds one lock.
 */
class CopyMisses(private val preferences: KeyValueStore) {
    enum class Kind { None, Old }

    @Serializable
    data class Counts(val none: Int = 0, val old: Int = 0)

    private var all: Map<String, Counts>
        get() = preferences.getString(KEY)?.let { runCatching { json.decodeFromString<Map<String, Counts>>(it) }.getOrNull() }.orEmpty()
        set(value) = preferences.putString(KEY, json.encodeToString(value))

    fun note(kind: Kind, host: String) = synchronized(CopyMisses) {
        val host = Discovery.normalizedHost(host)
        val counts = all[host] ?: Counts()
        all = all + (host to if (kind == Kind.None) counts.copy(none = counts.none + 1) else counts.copy(old = counts.old + 1))
    }

    /** Null when there are none. */
    fun counts(host: String): Counts? = synchronized(CopyMisses) { all[Discovery.normalizedHost(host)]?.takeIf { it != Counts() } }

    /** Forgets the counts of each host [gone] says, as its app is. */
    fun forget(gone: (String) -> Boolean) = synchronized(CopyMisses) {
        all = all.filterKeys { !gone(it) }
    }

    /** Takes away what a registration carried, keeping any counted while it was on its way. */
    fun clear(sent: Counts, host: String) = synchronized(CopyMisses) {
        val host = Discovery.normalizedHost(host)
        val counts = all[host] ?: return@synchronized
        val left = Counts(none = maxOf(counts.none - sent.none, 0), old = maxOf(counts.old - sent.old, 0))
        all = if (left == Counts()) all - host else all + (host to left)
    }

    companion object {
        const val KEY = "keepWarm.misses"
        val oldAfter = 24.hours
        private val json = Json { ignoreUnknownKeys = true }
    }
}
