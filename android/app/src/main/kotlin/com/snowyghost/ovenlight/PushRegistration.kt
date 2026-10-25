package com.snowyghost.ovenlight

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Pilot Light's registrations: this phone registers each app's push key ([PushKeys]) with the
 * app's connector, through the app's node, which makes the connector seal copies for it in the
 * mailbox. Until Android has a push address (Firebase Cloud Messaging, the Android plan's phase
 * 2), each registration asks for no alerts, no wakes and no sleep alert. Main thread only, like
 * the nodes; [scope] runs on it.
 */
class PushRegistration(
    private val keys: PushKeys,
    private val preferences: KeyValueStore,
    private val nodes: NodeManager,
    private val scope: CoroutineScope,
    private val now: () -> Instant = Instant::now,
    private val log: (String) -> Unit = {},
) {
    /**
     * What each connector took this launch. Each launch sends every registration once more, so
     * a connector that lost them, or was updated to take them, gets them; a connector doesn't
     * rewrite one that hasn't changed.
     */
    private val sent = ConcurrentHashMap<String, String>()
    private val sending = mutableSetOf<String>()
    private val misses = CopyMisses(preferences)

    /** Registers each app whose computer answered its node's last look, when due, and sends each removal still owed. */
    fun registerAll(apps: List<WebApp>) {
        retryPending()
        for (app in apps) {
            if (!app.hasConnector) continue
            val node = nodes.node(app) ?: continue
            if (node.state.value != NodeState.Ready || node.answers.value?.get(Discovery.normalizedHost(app.host)) != true) continue
            registerIfDue(app, node)
        }
    }

    /** Sends this phone's registration to the app's connector, when due. */
    fun registerIfDue(app: WebApp, node: MembershipNode) {
        val host = Discovery.normalizedHost(app.host)
        // One sent stands while its key does, nothing on Android changing a registration yet,
        // unless copies were missed since.
        if ((sent.containsKey(host) && misses.counts(host) == null) || host in sending || host in pending) return
        val session = node.makeSession(TIMEOUT) ?: return
        sending += host
        scope.launch {
            try {
                // The key is read, or made, off the main thread: Keystore and a file.
                val (body, missed) = withContext(Dispatchers.IO) { due(app) } ?: return@launch
                when (val outcome = post(missed?.let { body(body, it) } ?: body, host, session)) {
                    Outcome.Registered -> {
                        sent[host] = body
                        missed?.let { misses.clear(it, host) }
                    }
                    is Outcome.Refused -> log("$host refused the registration with ${outcome.status}")
                    // A connector without Pilot Light, or not reached: asked again at the next look.
                    Outcome.Unsupported, null -> {}
                }
            } finally {
                sending -= host
            }
        }
    }

    /**
     * The registration the app's connector is owed, with the app's key, made on first use, and
     * the copies missed since the last one, which ride along and are counted once. Due once each
     * launch and again whenever it changes. Null while none is due.
     */
    fun due(app: WebApp): Pair<String, CopyMisses.Counts?>? {
        val host = Discovery.normalizedHost(app.host)
        val key = keys.key(host, owner = !app.isShared, create = true) ?: return null
        val body = body(keys.publicKey(key))
        val missed = misses.counts(host)
        return (body to missed).takeIf { sent[host] != body || missed != null }
    }

    /**
     * An app removed from Ovenlight, [apps] those left. Its key goes, unless another app at its
     * host keeps it, so nothing its connector still seals opens here, and its connector is told
     * to forget this phone for it, now or each time Ovenlight looks until it can be: a computer
     * asleep when the app goes would otherwise go on sealing copies for a key that's gone.
     */
    suspend fun forget(app: WebApp, apps: List<WebApp>) {
        val host = Discovery.normalizedHost(app.host)
        if (apps.any { Discovery.normalizedHost(it.host) == host }) return
        val key = withContext(Dispatchers.IO) { keys.all().firstOrNull { it.host == host }?.key }
        forget(host, key, telling = app.hasConnector, through = app.membershipID)
    }

    /**
     * Forgets, as [forget] does, each key whose app is gone, as one a removal cut short leaves. A
     * guest's key is told through the membership of its network, if one is left.
     */
    suspend fun sweep(keeping: List<WebApp>, memberships: List<Membership>) {
        val hosts = keeping.map { Discovery.normalizedHost(it.host) }.toSet()
        for (key in withContext(Dispatchers.IO) { keys.all() }) {
            if (key.host in hosts) continue
            val membership = memberships.firstOrNull { it.networkDomain == InviteLink.networkDomain(key.host) }
            forget(key.host, key.key, telling = key.owner || membership != null, through = if (key.owner) null else membership?.id)
        }
        misses.forget { it !in hosts }
    }

    /**
     * [key]: the app's, if this phone has one. [telling]: its connector has this phone's
     * registration, which goes through the membership's node, or the owner's for null. The keys'
     * file is read and written off the main thread, as Keystore opens each key.
     */
    private suspend fun forget(host: String, key: ByteArray?, telling: Boolean, through: String?) {
        sent.remove(host)
        // An app added at the host later starts with none of these.
        misses.forget { it == host }
        // The removal names the key, so it's made before the key goes.
        if (telling && key != null) {
            pending = pending + (host to Pending(removal(keys.publicKey(key)), through, now().toEpochMilli()))
        }
        withContext(Dispatchers.IO) { keys.delete(host) }
        if (telling && key != null) retryPending()
    }

    /**
     * Sends each removal still owed, through the node that reaches its computer. One is done once
     * the connector answers, but for its own failure (5xx), and given up on after 30 days, or when
     * its share has ended, since the owner's connector then forgot this phone with it.
     */
    fun retryPending() {
        for ((host, owed) in pending) {
            if (host in sending) continue
            val node = if (owed.membershipID == null) nodes.owner else nodes.guestNode(owed.membershipID)
            if (node == null || now().toEpochMilli() - owed.since >= PENDING_FOR.inWholeMilliseconds) {
                pending = pending - host
                continue
            }
            if (node.state.value != NodeState.Ready) continue
            val session = node.makeSession(TIMEOUT) ?: continue
            sending += host
            scope.launch {
                val outcome = try {
                    post(owed.body, host, session)
                } finally {
                    sending -= host
                }
                if (outcome != null && (outcome !is Outcome.Refused || outcome.status < 500)) pending = pending - host
            }
        }
    }

    sealed interface Outcome {
        data object Registered : Outcome

        data object Unsupported : Outcome

        data class Refused(val status: Int) : Outcome
    }

    /** A removal owed to a removed app's connector, the guest membership whose node reaches it (null for the owner's own), and when, in epoch milliseconds. */
    @Serializable
    class Pending(val body: String, val membershipID: String? = null, val since: Long)

    private var pending: Map<String, Pending>
        get() = preferences.getString(PENDING_KEY)?.let { runCatching { json.decodeFromString<Map<String, Pending>>(it) }.getOrNull() }.orEmpty()
        set(value) = preferences.putString(PENDING_KEY, json.encodeToString(value))

    companion object {
        const val PENDING_KEY = "pilotLight.pendingOff"

        /** How long a removal waits for its computer before giving up on it. */
        val PENDING_FOR = 30.days

        private const val TIMEOUT = 20_000L
        private val json = Json { ignoreUnknownKeys = true }

        /** Posts a registration. Null when the connector couldn't be reached. */
        suspend fun post(body: String, host: String, send: Send): Outcome? {
            val answer = try {
                send(Request.Builder().url("https://$host/__ovenlight/push").post(body.toRequestBody("application/json".toMediaType())).build())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return null
            return when {
                answer.status == 200 -> Outcome.Registered
                answer.status == 404 && ConnectorError(answer.header(ConnectorError.header), answer.body) == ConnectorError.NotFound -> Outcome.Unsupported
                else -> Outcome.Refused(answer.status)
            }
        }

        /**
         * A registration: the app's key and its switches, with no address, so its connector seals
         * copies for this phone and sends it nothing. `alerts` sends the app's notifications,
         * `wakes` the relay's wakes, and `sleep` the computer's sleep alert (read only from the
         * owner): all off until Android has a push address. Keys in order, so the same
         * registration is the same bytes.
         */
        fun body(key: String): String = JsonObject(
            sortedMapOf("key" to JsonPrimitive(key), "alerts" to JsonPrimitive(false), "wakes" to JsonPrimitive(false), "sleep" to JsonPrimitive(false)),
        ).toString()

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
