package com.snowyghost.ovenlight

import java.io.File
import java.net.URI
import okhttp3.Request

// Fakes the JVM tests and the device tests share (src/sharedTest is in both source sets).

/** Settings in memory, under the same keys as the phone's. */
class MemoryStore : KeyValueStore {
    private val values = mutableMapOf<String, Any>()
    override fun getInt(key: String, default: Int) = values[key] as? Int ?: default
    override fun putInt(key: String, value: Int) {
        values[key] = value
    }
    override fun getString(key: String) = values[key] as? String
    override fun putString(key: String, value: String) {
        values[key] = value
    }
    override fun getBoolean(key: String) = values[key] as? Boolean ?: false
    override fun putBoolean(key: String, value: Boolean) {
        values[key] = value
    }
    override fun remove(key: String) {
        values.remove(key)
    }
}

/** A node that reports whatever status the test sets. */
class FakeNode(val id: String, private val clients: FakeClients, val authKey: String = "") : TailnetNode {
    var closed = false
    var loggedOut = false
    override fun start() {
        check(!closed) { "node closed" }
        clients.onStart()
        clients.startError?.let { throw Exception(it) }
    }
    override fun waitUp(timeoutMillis: Long) {
        clients.upError?.let { throw Exception(it) }
    }
    override fun statusJSON(): String {
        clients.statusReads += 1
        clients.onStatus()
        return clients.status[id] ?: clients.anyStatus ?: error("no status")
    }
    /** As ipnlocal's: at NeedsLogin with no page it logs in afresh under a new key, which drops a login control took before its netmap, and a page shows up. */
    override fun loginInteractive() {
        clients.loginRequests += 1
        if (clients.status[id]?.let(TailnetStatus::decode)?.signInURLGone == true) clients.status[id] = status("NeedsLogin", authURL = "https://login.tailscale.com/a/afresh")
    }
    override fun logout() {
        clients.onLogout()
        clients.logoutError?.let { throw Exception(it) }
        loggedOut = true
    }
    override fun close() {
        closed = true
    }
}

/**
 * The Go core and its proxy, faked: nodes report the statuses set here (by membership, else
 * [anyStatus]), and requests answer by URL from [pages], or from [respond] when it's set.
 */
class FakeClients : TailnetClients {
    val status = mutableMapOf<String, String>()
    var anyStatus: String? = null
    val pages = mutableMapOf<String, FetchResponse>()
    var respond: ((Request) -> FetchResponse?)? = null

    /** Answers each request in its own time, ahead of [respond] and [pages], when set. */
    var answering: (suspend (Request) -> FetchResponse?)? = null
    val nodes = mutableListOf<FakeNode>()
    val forgotten = mutableListOf<String>()

    /** Each request's route key and URL. */
    val fetched = mutableListOf<Pair<String, String>>()
    val requests = mutableListOf<Request>()
    var upError: String? = null
    var startError: String? = null

    /** What each node's logout throws, as one offline does once its 5 s are up. */
    var logoutError: String? = null

    /** Runs inside each node's logout, as the core's blocking call would. */
    var onLogout: () -> Unit = {}

    /** Runs before each request is answered, so a test can hold one in flight. */
    var beforeAnswer: suspend () -> Unit = {}

    /** Runs inside each node's start, as the core's blocking call would. */
    var onStart: () -> Unit = {}

    /** Runs inside each status read, as the core's blocking call would. */
    var onStatus: () -> Unit = {}
    var loginRequests = 0
    var statusReads = 0

    /** The name each node was made under, in order. */
    val hostNames = mutableListOf<String>()

    override fun newNode(id: String, directory: File, hostName: String, controlURL: String, authKey: String): TailnetNode {
        check(nodes.none { it.id == id && !it.closed }) { "membership $id already has an open node" }
        hostNames += hostName
        return FakeNode(id, this, authKey).also { nodes += it }
    }

    override fun session(routeKey: String, timeoutMillis: Long, totalMillis: Long): Send = { request ->
        fetched += routeKey to request.url.toString()
        requests += request
        beforeAnswer()
        val answering = answering
        if (answering != null) answering(request) else respond?.invoke(request) ?: pages[request.url.toString()]
    }

    /** How many copy sessions were made: a copy fetch makes one once its wait is over. */
    var copySessions = 0

    override fun copySession(routeKey: String): Send = session(routeKey, 45_000, 120_000).also { copySessions++ }

    override fun forget(membershipID: String) {
        forgotten += membershipID
    }
}

/** A node's status as the Go core writes it, in the tailnet [suffix] names. */
internal fun status(backend: String, authURL: String = "", peers: String = "", self: String = "", suffix: String = "tailabc123.ts.net") =
    """{"BackendState":"$backend","AuthURL":"$authURL",$self"Peer":{$peers},"User":{"1":{"LoginName":"riley@example.com","DisplayName":"Riley"}},""" +
        """"CurrentTailnet":{"Name":"riley@example.com","MagicDNSSuffix":"$suffix"}}"""

/** Someone who shared [apps] with this phone, and [joining] still on its way, as Settings' Shared with you shows them. */
fun sharedOwner(id: String, owner: String, vararg apps: String, joining: List<Pair<String, String?>> = emptyList()) = SharedOwner(
    id, owner,
    apps.map { WebApp(name = it, startURL = URI("https://${it.lowercase().replace(' ', '-')}.tail2.ts.net/"), membershipID = id, sharedBy = owner) },
    joining.map { (app, stopped) ->
        val slug = app.lowercase().replace(' ', '-')
        InviteLink(URI("https://controlplane.tailscale.com"), key = "tskey-x", owner = owner, app = slug, invite = "i-$slug", host = "$slug.tail2.ts.net", name = app, to = "Sam") to stopped
    },
)
