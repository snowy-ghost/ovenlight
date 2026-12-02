package com.snowyghost.ovenlight

import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import java.net.URI
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Keep Warm: while an app's computer can't be reached, Ovenlight opens a read-only copy of
 * the app at its own address, so the page finds the storage it left there. The copy comes
 * from the app's connector while the app is live ([CopyFetcher]), is kept with the app's data
 * store ([CopyStore]), and is answered inside the app's own web view ([CopyServer]), whose
 * route is cleared meanwhile, so nothing the copy misses leaves the phone (see AppPage).
 */
object KeepWarm {
    /** Only apps with a connector, at their tailnet names, as on iPhone: only a connector keeps copies. */
    fun isAvailable(app: WebApp): Boolean = app.hasConnector && Discovery.normalizedHost(app.host).endsWith(".ts.net")

    /** How long an app waits for its node before showing its copy instead. */
    val nodeWait = 5.seconds

    /** How often a live app brings a new copy from its computer. */
    val refreshInterval = 10.minutes

    /**
     * How long a page that just loaded gets to fetch what it shows, before the copy is asked
     * for: the connector records those requests as they pass. Debug builds can shorten it.
     */
    var settle = 10.seconds

    /** How long Try again over a copy says it's looking for the computer, and looks for it when the copy doesn't by itself. */
    val lookAgain = 15.seconds

    /**
     * How long the address stays cleared after the copy's page gave way to an empty one: what
     * the copy's page sent as it went, a beacon or a keepalive fetch, meets the cleared route.
     */
    val drain = 1.seconds

    /** Where a request goes: what [CopyServer.serves] checks, and the target a copy names its answer by. */
    class Address(val scheme: String, val host: String, val port: Int, val target: String)

    /**
     * [url] as WebView hands it over, split by hand: java.net.URI refuses what Chromium sends
     * raw, `{ } | ^` and backticks in a query and `| ^` in a path. The target is the path and
     * query as the connector records them (Go's `RequestURI`): the query as sent, and a path
     * Go would escape again, escaped as Go does.
     */
    fun address(url: String): Address? {
        val schemeEnd = url.indexOf("://").takeIf { it > 0 } ?: return null
        val rest = url.substring(schemeEnd + 3).substringBefore('#')
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd).substringAfterLast('@')
        val portStart = authority.lastIndexOf(':').takeIf { it > authority.lastIndexOf(']') } ?: -1
        val host = if (portStart < 0) authority else authority.substring(0, portStart)
        val port = if (portStart < 0 || portStart == authority.lastIndex) -1 else authority.substring(portStart + 1).toIntOrNull() ?: return null
        val request = rest.substring(authorityEnd)
        val path = goPath(request.substringBefore('?').ifEmpty { "/" })
        val target = if ('?' in request) "$path?${request.substringAfter('?')}" else path
        return Address(url.substring(0, schemeEnd).lowercase(), host.removePrefix("[").removeSuffix("]"), port, target)
    }

    fun target(url: URI): String = address(url.toString())?.target ?: "/"

    /** Go's `EscapedPath`: [raw] when Go takes it as it is, else its decoded form escaped as Go escapes a path. */
    private fun goPath(raw: String): String {
        if (raw.all { it in "!$&'()*+,;=:@[]%" || !goEscapes(it) }) return raw
        val decoded = runCatching { decode(raw) }.getOrNull() ?: return raw
        return buildString { decoded.forEach { b -> val c = (b.toInt() and 0xFF).toChar(); if (goEscapes(c)) append("%%%02X".format(c.code)) else append(c) } }
    }

    /** Whether Go escapes [c] in a path (`shouldEscape` for `encodePath`). */
    private fun goEscapes(c: Char): Boolean = when {
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' -> false
        c in "-_.~" -> false
        c in "$&+,/:;=@" -> false
        else -> true
    }

    /** Percent-decodes [text] to its bytes; a bad escape throws, as Go refuses the request. */
    private fun decode(text: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < text.length) {
            if (text[i] == '%') {
                // Two ASCII hex digits, as Go's unhex takes: toInt(16) would also take "+1" and "-1".
                val (high, low) = text.substring(i + 1, i + 3).map { if (it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F') it.digitToInt(16) else throw IllegalArgumentException("bad escape") }
                out.write(high * 16 + low)
                i += 3
            } else {
                text[i].toString().toByteArray().forEach { out.write(it.toInt()) }
                i++
            }
        }
        return out.toByteArray()
    }
}

/** The start page's request target, which a copy must hold to be shown. */
val WebApp.copyStartTarget: String get() = KeepWarm.target(startURL)

/**
 * Keep Warm for one app's web view: opening and closing its copy, and bringing a fresh one
 * while the app is live. Main thread only, but [server], which the view's interceptor reads.
 */
class KeepWarmSession(
    val app: WebApp,
    /** A session through the app's node for the copy, null while the node is down. */
    private val makeSession: () -> Send?,
    private val scope: CoroutineScope,
) {
    /** The copy open at the app's address, which the page's interceptor answers from. */
    @Volatile
    var server: CopyServer? = null
        private set

    /** The open under way (see [open]), and whether a close came during it. */
    private var opening: Deferred<Instant?>? = null
    private var abandoned = false

    /** When the copy open was found past its age (see [goesForAge]), which its close deletes. */
    private var aged: Instant? = null

    /**
     * Opens the copy at the app's address, and returns when the copy was made, or null when
     * there's none to show: no copy, one without the app's start page, one built for someone
     * other than the person the app's computer takes this phone for, as after a move the copy's
     * drop hasn't caught up with (CopyStore.copy), one the page on screen didn't make way
     * for, one whose revocation is under way ([revoking]) or that is going ([removing]), or a
     * starter past its expiry. The copy's own words name the app [appName], as it's named now. [clear] makes way
     * (AppPage.clearPage), with the copy read and not yet answering.
     * [refused] runs for each change the copy turns down, off the main thread. One open at a
     * time: the page's own open runs once for every call meanwhile (AppPage.showCopy).
     */
    suspend fun open(appName: String, refused: () -> Unit = {}, clear: suspend (CopyServer) -> Boolean = { true }): Instant? {
        if (server != null || revoking.containsKey(app.dataStoreID) || going.containsKey(app.dataStoreID)) return null
        if (starterExpired(app)) return null
        // From here no new copy may replace the copy's files under the page, and a fetch under
        // way ends first.
        abandoned = false
        aged = null
        val id = app.dataStoreID
        showing[id] = (showing[id] ?: 0) + 1
        val task = scope.async(start = CoroutineStart.LAZY) { start(appName, refused, clear) }
        opening = task
        try {
            return task.await()
        } finally {
            if (opening === task) opening = null
        }
    }

    private suspend fun start(appName: String, refused: () -> Unit, clear: suspend (CopyServer) -> Boolean): Instant? {
        val id = app.dataStoreID
        stopFetching(id)
        // Counted before the copy is read, off the main thread, since the store's lock may be held across file work.
        // Read off the main thread: a manifest can run to megabytes.
        val copy = withContext(Dispatchers.IO) {
            CopyStore.shared.fetching(id, true)
            CopyStore.shared.copy(id)
        }
        if (copy?.manifest?.entry(app.copyStartTarget) == null) {
            stopShowing(id)
            return null
        }
        val server = CopyServer(CopyResponder(Discovery.normalizedHost(app.host), appName, app.copyStartTarget, copy), refused)
        // Closed meanwhile, as when the pool drops the view: the address stays as it is, perhaps
        // with the copy of the view that replaced this one.
        val cleared = !abandoned && clear(server)
        if (!cleared || abandoned) {
            stopShowing(id)
            return null
        }
        this.server = server
        return copy.manifest.made
    }

    /** Sends the app's address back to its computer, or, while the copy opens, keeps the open from taking it. */
    fun close() {
        if (opening != null) abandoned = true
        val server = server ?: return
        this.server = null
        stopShowing(app.dataStoreID)
        aged?.let { now -> scope.launch(Dispatchers.IO) { CopyStore.shared.expireIfAged(app.dataStoreID, now) } }
    }

    /**
     * The view showing the copy is gone. What its page still sends goes out after it, past its
     * interceptor, and meets the cleared route: the copy counts as shown, and the address
     * waits to go back ([routeLive]), until [KeepWarm.drain] has passed.
     */
    fun drop() {
        if (opening != null) abandoned = true
        if (server == null) return
        val id = app.dataStoreID
        draining[id] = (draining[id] ?: 0) + 1
        scope.launch {
            delay(KeepWarm.drain)
            close()
            val left = (draining[id] ?: 1) - 1
            if (left > 0) {
                draining[id] = left
            } else {
                draining.remove(id)
                waiting.remove(id)?.forEach { it() }
            }
        }
    }

    /** Whether this phone has a copy of the app to show. */
    val hasCopy: Boolean get() = CopyStore.shared.stamp(app.dataStoreID) != null

    /**
     * What the owner hears of an opening where the copy would step in (see [CopyMisses]): none to show, or one older than a day.
     * A copy [CopyStore.warm] hasn't read yet is read now, off the main thread, so it never counts as none.
     * Nothing while the phone itself has no network ([online]): the owner reads the count as openings while
     * their computer couldn't be reached, which an offline phone can't know, and a later opening still counts.
     */
    suspend fun miss(now: Instant = Instant.now(), online: Boolean = TailnetCore.online.value): CopyMisses.Kind? {
        if (!online) return null
        val stamp = withContext(Dispatchers.IO) { CopyStore.shared.readStamp(app.dataStoreID, now) } ?: return CopyMisses.Kind.None
        return CopyMisses.Kind.Old.takeIf { java.time.Duration.between(stamp.made, now).toMillis() > CopyMisses.oldAfter.inWholeMilliseconds }
    }

    /**
     * Whether the copy open is past its age at [now], by the store's own test, the one [CopyStore.warm]
     * expires by ([CopyStore.hasAged]). Once it is, closing it deletes the store's copy too, unless a
     * fetch may be writing to it: its page closes it first ([AppPage.dropIfAged]), so no file goes from
     * under a page still showing it.
     */
    fun goesForAge(now: Instant = Instant.now()): Boolean {
        if (server == null || !CopyStore.shared.hasAged(app.dataStoreID, now)) return false
        aged = now
        return true
    }

    /** Whether the copy is open, at the app's address. */
    val isOpen: Boolean get() = server != null

    /** Whether the copy on screen holds [url]'s page, so it can open there. */
    fun holds(url: String): Boolean {
        val server = server ?: return false
        val address = KeepWarm.address(url) ?: return false
        return server.serves(address) && server.responder.copy.manifest.entry(address.target) != null
    }

    /**
     * Brings a new copy unless the one here, or the last try, is recent, once the page has had
     * a moment to settle: the connector records the page's own requests as they pass.
     */
    fun refreshIfDue(now: Instant = Instant.now()) = refreshIfDue(app, makeSession, scope, now)

    companion object {
        /** The time [starterExpired] reads, which tests move on. */
        @Volatile
        internal var clock: () -> Instant = Instant::now

        /**
         * Whether [app] is a starter past the expiry its connector signed into it, at [clock]'s
         * time, by the test GuestManager.resumePending removes its copy by. Such a copy doesn't
         * open, and a page brought back to it goes ([AppPage.dropIfAged]).
         */
        fun starterExpired(app: WebApp): Boolean = app.starterExpires?.isBefore(clock()) == true

        /** When each store last asked its computer for a copy, this launch, and whether a look asked (see [refreshIfDue]). */
        private val asked = mutableMapOf<UUID, Ask>()

        private class Ask(val at: Instant, val byLook: Boolean)

        /** The fetch under way for each store. */
        val fetches = mutableMapOf<UUID, Job>()

        /** The fetches that haven't asked yet, each true when a look started it (see [refreshIfDue]). */
        private val waits = mutableMapOf<Job, Boolean>()

        /** Whether Ovenlight is away by AppLifecycle's leaving rules: no fetch waits then (see [setAway]). */
        private var away = false

        /**
         * How many sessions show or open each store's copy, which no new copy may replace under
         * them, and which doesn't go for its age meanwhile (counted as a fetch, see
         * [CopyStore.fetching]). A view the pool drops and the one that replaces it can both count.
         */
        private val showing = mutableMapOf<UUID, Int>()

        /** What waits for each store's copy to stop showing (see [untilClosed]). */
        private val closing = mutableMapOf<UUID, MutableList<() -> Unit>>()

        /** Dropped views whose pages may still send, by store, and the routes waiting for them. */
        private val draining = mutableMapOf<UUID, Int>()
        private val waiting = mutableMapOf<UUID, MutableList<() -> Unit>>()

        /** A session for an app Keep Warm can serve, or null, as for one loaded without a node. */
        fun create(app: WebApp, node: MembershipNode?, scope: CoroutineScope): KeepWarmSession? =
            if (node == null || !KeepWarm.isAvailable(app)) null else KeepWarmSession(app, node::copySession, scope)

        /**
         * Runs [route], which sends a store's address to its computer, once no dropped view of
         * the store may still send anything from its copy.
         */
        fun routeLive(storeID: UUID, route: () -> Unit) {
            if (draining[storeID] == null) route() else waiting.getOrPut(storeID) { mutableListOf() } += route
        }

        /** Returns once no dropped view of the store may still send anything from its copy (see [routeLive]). */
        suspend fun untilLive(storeID: UUID) {
            if (draining[storeID] == null) return
            suspendCancellableCoroutine { done -> routeLive(storeID) { done.resume(Unit) } }
        }

        /**
         * Returns once the store's copy shows nowhere, an open under way included, and nothing a
         * dropped view's page still sends from it can follow (see [untilLive]).
         */
        suspend fun untilClosed(storeID: UUID) {
            if (showing[storeID] != null) suspendCancellableCoroutine { done -> closing.getOrPut(storeID) { mutableListOf() } += { done.resume(Unit) } }
            untilLive(storeID)
        }

        private fun stopShowing(id: UUID) {
            val count = showing[id] ?: return
            CopyStore.shared.fetching(id, false)
            if (count > 1) {
                showing[id] = count - 1
            } else {
                showing.remove(id)
                closing.remove(id)?.forEach { it() }
            }
        }

        /**
         * Brings a new copy of [app] through [makeSession], once [KeepWarm.settle] has passed in
         * front (see [setAway]), unless the one here, or the last try, is recent. A page's call
         * replaces a fetch a look started ([afterLook]) that hasn't asked yet: its app opened
         * meanwhile, and the page's own fetch, after its load, holds what that load asked for. It
         * never replaces a page's own, so a page that loads itself again every few seconds still
         * gets its fetch 10 seconds after its first load. A look's try never stands for a page's:
         * one that found no copy, as for a guest who hasn't opened the app since Keep Warm covered
         * guests, would otherwise keep the copy this load makes from the phone for ten minutes. A
         * move makes the new person's due at once ([dropCopy]).
         */
        fun refreshIfDue(app: WebApp, makeSession: () -> Send?, scope: CoroutineScope, now: Instant = Instant.now(), afterLook: Boolean = false) {
            val id = app.dataStoreID
            if (away || showing[id] != null || going.containsKey(id)) return
            if (asked[id]?.let { recent(it.at, now) && (afterLook || !it.byLook) } == true) return
            if (CopyStore.shared.stamp(id, now)?.let { recent(it.fetched, now) } == true) return
            fetches[id]?.let { under ->
                if (afterLook || waits[under] != true) return
                // It hasn't asked, so it hasn't counted as a try.
                under.cancel()
            }
            val host = Discovery.normalizedHost(app.host)
            val start = app.copyStartTarget
            lateinit var job: Job
            job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    delay(KeepWarm.settle)
                    // A session through the node as it is once the wait is over, and the try counts from here.
                    val send = makeSession() ?: return@launch
                    waits -= job
                    asked[id] = Ask(Instant.now(), afterLook)
                    val outcome = withContext(Dispatchers.IO) { CopyFetcher.refresh(host, start, id, send, CopyStore.shared) }
                    OvenlightLog.i("$host: copy ${outcome.name.lowercase().replace("updated", "fetched")}")
                } finally {
                    waits -= job
                    if (fetches[id] === job) fetches.remove(id)
                }
            }
            fetches[id] = job
            waits[job] = afterLook
            job.start()
        }

        /**
         * As the person [app]'s computer takes this phone for changes (CopyStore.person), as after
         * a move: deletes the copy unless it is that person's, and brings theirs through
         * [makeSession] at once, however recent the last try, copy or not. The pages that show the
         * copy, on screen or kept by the pool, close first through [close], as when access to the
         * app ends (GuestManager.closePages).
         */
        fun dropCopy(app: WebApp, close: () -> Unit, makeSession: () -> Send?, scope: CoroutineScope) {
            val id = app.dataStoreID
            if (showing[id] != null) close()
            scope.launch {
                // What a closed page's copy may still send goes first (see drop).
                untilLive(id)
                var dropped = false
                // A fetch under way could bring the old copy back.
                removing(id) {
                    // A page still opening it as it closed counts until its open ends: refreshCopies drops it.
                    if (showing[id] != null) return@removing
                    withContext(Dispatchers.IO) { CopyStore.shared.run { if (stamp(id)?.person != person(id)) remove(id) } }
                    dropped = true
                }
                if (!dropped) return@launch
                asked -= id
                refreshIfDue(app, makeSession, scope, afterLook = true)
            }
        }

        /**
         * Runs another fetch of a store's copy (the mailbox's) as one of these: never while a page
         * shows the copy, its data is going or another fetch is under way (null then), and ended
         * by the copy opening, the store going or the caller's cancellation.
         */
        suspend fun <T> fetch(storeID: UUID, scope: CoroutineScope, work: suspend () -> T): T? {
            if (showing[storeID] != null || fetches[storeID] != null || going.containsKey(storeID)) return null
            val job = scope.async(Dispatchers.IO) { work() }
            fetches[storeID] = job
            return try {
                job.await()
            } catch (e: CancellationException) {
                job.cancel()
                // It stays under way until it has ended (see stopFetching).
                withContext(NonCancellable) { job.join() }
                // Ended by the copy opening or the store going: the caller goes on.
                if (!currentCoroutineContext().isActive) throw e
                null
            } finally {
                if (fetches[storeID] === job) fetches.remove(storeID)
            }
        }

        /** Whether a store's copy is on screen now. */
        fun isShowing(storeID: UUID): Boolean = showing[storeID] != null

        /** A time ahead of [now], as when the phone's clock was set back since, counts as due, as the lock counts one. */
        fun recent(at: Instant, now: Instant) = java.time.Duration.between(at, now).toMillis() in 0 until KeepWarm.refreshInterval.inWholeMilliseconds

        /** Stores whose copy is going, with how many removals each: no fetch starts and no copy opens for them (see [removing]). */
        private val going = ConcurrentHashMap<UUID, Int>()

        /**
         * Runs [remove], which deletes stores' copies, once the fetches under way have ended, and
         * with none starting meanwhile: a fetch could bring a copy back. Returns what [remove] does.
         */
        suspend fun <T> removing(storeIDs: List<UUID>, remove: suspend () -> T): T {
            for (id in storeIDs) going.merge(id, 1, Int::plus)
            try {
                for (id in storeIDs) stopFetching(id)
                return remove()
            } finally {
                for (id in storeIDs) going.computeIfPresent(id) { _, n -> (n - 1).takeIf { it > 0 } }
            }
        }

        suspend fun <T> removing(storeID: UUID, remove: suspend () -> T): T = removing(listOf(storeID), remove)

        /**
         * Deletes [apps]' copies, which a new push key for their host is about to make useless,
         * through [remove], then makes the key with [rekey], with no fetch under way or starting
         * meanwhile: one under the old key would bring its copy back after it. A copy on screen
         * closes first through [close], never the live page, and each app asks for a new copy at
         * once through [makeSession], as after a move ([dropCopy]).
         */
        suspend fun wipe(
            apps: List<WebApp>, close: (List<WebApp>) -> Unit, remove: (UUID) -> Unit, makeSession: (WebApp) -> (() -> Send?)?, scope: CoroutineScope,
            rekey: suspend () -> Unit,
        ) {
            removing(apps.map { it.dataStoreID }) {
                apps.filter { showing[it.dataStoreID] != null }.takeIf { it.isNotEmpty() }?.let(close)
                withContext(Dispatchers.IO) { for (app in apps) remove(app.dataStoreID) }
                rekey()
            }
            for (app in apps) {
                asked -= app.dataStoreID
                makeSession(app)?.let { refreshIfDue(app, it, scope, afterLook = true) }
            }
        }

        /** Stores whose revocation is under way, with how many each: no copy opens for them (see [revoking]). */
        private val revoking = ConcurrentHashMap<UUID, Int>()

        /**
         * Runs [revoke], which closes a store's copy and takes it away, with no open of the copy
         * starting meanwhile: one would keep it showing, and the revocation from applying.
         */
        suspend fun <T> revoking(storeID: UUID, revoke: suspend () -> T): T {
            revoking.merge(storeID, 1, Int::plus)
            try {
                return revoke()
            } finally {
                revoking.computeIfPresent(storeID) { _, n -> (n - 1).takeIf { it > 0 } }
            }
        }

        /**
         * Ends the fetch under way for a store whose data is going, and waits for it. It stays
         * under way until it has ended, so a second removal meanwhile waits for it too: one past
         * its last check for cancellation still commits.
         */
        private suspend fun stopFetching(storeID: UUID) {
            val fetch = fetches[storeID] ?: return
            fetch.cancel()
            try {
                fetch.join()
            } finally {
                // One cancelled before it ran never reaches its own finally.
                if (fetch.isCompleted && fetches[storeID] === fetch) fetches.remove(storeID)
            }
        }

        /**
         * Ovenlight left (true) or came back (false). Leaving ends every fetch that hasn't asked
         * yet, and none starts until Ovenlight is back: a wait counts only time in front, and a
         * fetch that hasn't asked never counted as a try. The return's look and the page back on
         * screen start their own. One that has asked runs on.
         */
        fun setAway(away: Boolean) {
            this.away = away
            if (!away) return
            val stopped = waits.keys.toSet()
            waits.clear()
            fetches.values.removeAll(stopped)
            stopped.forEach { it.cancel() }
        }
    }
}

// The copy's words. Shared copy says "phone"; Android's own words are sentence case.

/** The label over a page that shows a copy, in the chrome's pill. */
fun ConnectionCopy.copyFrom(made: Instant, now: Instant = Instant.now(), hours24: Boolean) = "Saved copy from ${copyTime(made, now, hours24)}"

/** What a tile whose app opens its copy does, in [badge]. */
fun ConnectionCopy.opensCopy(made: Instant, now: Instant = Instant.now(), hours24: Boolean) = "Opens a saved copy from ${copyTime(made, now, hours24)}"

/**
 * What an app tile's badge, or its dimming, means, in words: TalkBack's state for the tile, and
 * the last line of its menu's header for a person who sees only the tile. Null for a tile with neither.
 */
fun ConnectionCopy.badge(appOffline: Boolean, copyMade: Instant?, phoneOffline: Boolean, cantBeReached: String, hours24: Boolean, now: Instant = Instant.now()): String? = when {
    !appOffline -> null
    copyMade != null -> opensCopy(copyMade, now, hours24)
    phoneOffline -> offlineStatus
    else -> cantBeReached
}

/** The same, short enough for the chrome's handle: the time, or the day without its year. */
fun ConnectionCopy.copyTag(made: Instant, now: Instant = Instant.now(), hours24: Boolean) = "Saved ${if (sameDay(made, now)) time(made, hours24) else day(made, "MMMd")}"

/** Whose computer a copy waits for, as the person reading it says it: [owner]'s, or for their own app, theirs. */
fun ConnectionCopy.computer(owner: String?) = owner?.let { "$it’s computer" } ?: "your computer"

fun ConnectionCopy.lookingFor(owner: String?) = "Looking for ${computer(owner)}…"

fun ConnectionCopy.tryingAgain(app: String) = "Trying $app again…"

val ConnectionCopy.lookingTag get() = "Looking…"

// While a copy stays for what the person typed in it though its computer answers: the label,
// the handle's tag and the dialog's button, what TalkBack hears once as the label shows, the
// label's click label, and the dialog that asks before going live.
fun ConnectionCopy.canGoLive(app: String) = "$app can go live"
val ConnectionCopy.goLive get() = "Go live"
fun ConnectionCopy.canGoLiveSaid(app: String) = "$app can go live. What you typed here won’t come along."
val ConnectionCopy.aboutGoLive get() = "Show what going live does"
val ConnectionCopy.goLiveTitle get() = "Go live?"
fun ConnectionCopy.goLiveDetail(app: String) =
    "$app can be reached again. Going live loads the page fresh, so what you typed in this saved copy won’t come along. Copy anything you want to keep first."
val ConnectionCopy.notSaved get() = "Not saved: this is a copy"
val ConnectionCopy.notSavedTag get() = "Not saved"

fun ConnectionCopy.showingCopy(made: Instant, now: Instant = Instant.now(), hours24: Boolean) = "Showing a saved copy from ${copyTime(made, now, hours24)}"

fun ConnectionCopy.liveAgain(app: String) = "$app is live again"

val ConnectionCopy.liveAgainTag get() = "Live again"

fun ConnectionCopy.feedbackWhenBack(owner: String?) = "When ${computer(owner)} is back"

val ConnectionCopy.copyTitle get() = "This is a saved copy"

/** What tapping the pill's copy label does, for TalkBack. */
val ConnectionCopy.aboutCopy get() = "Show what this copy is"

/**
 * The time a copy was made today, on the phone's 12 or 24-hour clock ([hours24]), "yesterday" with the time,
 * the day this year, or the day and year before that.
 */
fun ConnectionCopy.copyTime(made: Instant, now: Instant = Instant.now(), hours24: Boolean): String = when {
    sameDay(made, now) -> time(made, hours24)
    sameDay(made.atZone(ZoneId.systemDefault()).plusDays(1).toInstant(), now) -> "yesterday, ${time(made, hours24)}"
    made.atZone(ZoneId.systemDefault()).year == now.atZone(ZoneId.systemDefault()).year -> day(made, "MMMd")
    else -> day(made, "yMMMd")
}

/**
 * [appDown] when the computer answers and the app on it is what doesn't. [ownSlug] is the slug of the
 * person's own app, null for a shared one: it adds how to stop keeping a copy.
 */
fun ConnectionCopy.copyDetail(app: String, owner: String?, made: Instant, now: Instant = Instant.now(), hours24: Boolean, offline: Boolean = false, appDown: Boolean = false, ownSlug: String? = null): String {
    val copy = "you’re seeing a saved copy of $app from ${copyTime(made, now, hours24)}. You can look around, but changes made here aren’t saved. Make them once"
    val detail = when {
        offline -> "This phone is offline, so $copy you’re back online."
        appDown -> "$app isn’t responding on ${computer(owner)}, so $copy it’s back."
        else -> "${if (owner == null) "Your computer" else computer(owner)} can’t be reached, so $copy it’s back."
    }
    return ownSlug?.let { "$detail\n\nTo stop keeping a copy, run ovenlight publish --slug $it --keep-warm off on your computer." } ?: detail
}

private fun sameDay(a: Instant, b: Instant) = a.atZone(ZoneId.systemDefault()).toLocalDate() == b.atZone(ZoneId.systemDefault()).toLocalDate()

private fun time(at: Instant, hours24: Boolean): String = clockTime(at.atZone(ZoneId.systemDefault()).toLocalTime(), hours24)

/**
 * "4:30 PM", or on a phone set to 24-hour time, "16:30": how every English line shows a time.
 * ROOT keeps the digits Western on a phone set to another script's, as the words around them are
 * English. A no-break space holds AM or PM to its time at the end of a line.
 */
fun clockTime(time: LocalTime, hours24: Boolean): String =
    if (hours24) "%02d:%02d".format(Locale.ROOT, time.hour, time.minute)
    else "%d:%02d\u00A0%s".format(Locale.ROOT, (time.hour + 11) % 12 + 1, time.minute, if (time.hour < 12) "AM" else "PM")

/** Whether the phone's clock is set to 24 hours, which copy times follow, as the status bar does. */
@Composable
fun hours24(): Boolean = DateFormat.is24HourFormat(LocalContext.current)

/**
 * The day in the order of the phone's region for [skeleton], such as "Oct 20" for MMMd, in English
 * like the words around it, and so with Western digits.
 */
private fun day(at: Instant, skeleton: String): String {
    val locale = Locale.Builder().setLanguage("en").setRegion(Locale.getDefault().country).build()
    return DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale).withZone(ZoneId.systemDefault()).format(at)
}
