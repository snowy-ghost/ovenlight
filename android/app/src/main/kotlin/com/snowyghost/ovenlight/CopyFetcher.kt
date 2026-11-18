package com.snowyghost.ovenlight

import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request

/**
 * Brings an app's copy from its computer, over the tailnet, while the app is live: the
 * manifest, then the bodies this phone lacks, each checked against its hash, then the
 * manifest swapped in. A copy that can't be completed leaves the one before in place.
 */
object CopyFetcher {
    enum class Outcome {
        Updated,

        /**
         * The connector keeps no copy for this person (Keep Warm off, or a connector without
         * it), and said so with 404 `not_found`, or its copy lacks the start page: the one here
         * was deleted.
         */
        Removed,
        Failed,
    }

    const val PARALLEL = 4

    /** How much of an answer a request reads, as its [Request.tag]: more is no answer (see TailnetCore). */
    class Cap(val bytes: Long)

    /**
     * [start] is the app's start page, as a request target: a copy without it is never shown,
     * and takes the one here as the 404 does.
     */
    suspend fun refresh(host: String, start: String, storeID: UUID, send: Send, store: CopyStore, now: Instant = Instant.now()): Outcome {
        val answer = get(send, "https://$host/__ovenlight/copy", CopyManifest.MAX_BODY) ?: return Outcome.Failed
        // Only the connector's own 404 says there's no copy: an answer without its code
        // never deletes anything (protocol.md, Compatibility).
        if (answer.status == 404 && ConnectorError(answer.header(ConnectorError.header), answer.body) == ConnectorError.NotFound) {
            store.remove(storeID)
            return Outcome.Removed
        }
        val manifest = CopyManifest.decode(answer.body)
        if (answer.status != 200 || manifest == null) return Outcome.Failed
        // Only for the person this phone is at its computer, as only theirs would replace it.
        if (manifest.entry(start) == null) {
            if (store.person(storeID)?.let { it != manifest.person } == true) return Outcome.Failed
            store.remove(storeID)
            return Outcome.Removed
        }
        return store.fetching(storeID, now) {
            store.collect(storeID, manifest, now)
            // Each body once, read up to the size its manifest gives it.
            val missing = manifest.entries.groupBy { it.body }.mapValues { (_, entries) -> entries.maxOf { it.size } }
                .filterKeys { !store.hasBody(it, storeID) }
            val complete = eachBody(missing, store) { hash, size -> fetchBody(hash, size, host, storeID, send, store) }
            // Cancelled: the store is going, and nothing may bring its copy back.
            if (!complete || !currentCoroutineContext().isActive) {
                Outcome.Failed
            } else if (runCatching { store.commit(answer.body, now, storeID, now = now) }.isSuccess) {
                Outcome.Updated
            } else {
                Outcome.Failed
            }
        }
    }

    /**
     * Brings each of [bodies], a body's hash to the size it's read up to, [PARALLEL] at a time: false once one fails, and no more are
     * started. None is brought when together they'd leave less free in [store] than a download must.
     */
    suspend fun eachBody(bodies: Map<String, Long>, store: CopyStore, bring: suspend (hash: String, size: Long) -> Boolean): Boolean {
        if (bodies.isNotEmpty() && !store.leavesRoom(bodies.values.sum())) return false
        val missing = bodies.entries.iterator()
        val next = Mutex()
        val complete = AtomicBoolean(true)
        coroutineScope {
            repeat(PARALLEL) {
                launch {
                    while (complete.get()) {
                        val (hash, size) = next.withLock { if (missing.hasNext()) missing.next() else null } ?: break
                        if (!bring(hash, size)) complete.set(false)
                    }
                }
            }
        }
        return complete.get()
    }

    private suspend fun fetchBody(hash: String, size: Long, host: String, storeID: UUID, send: Send, store: CopyStore): Boolean {
        val answer = get(send, "https://$host/__ovenlight/copy/$hash", size) ?: return false
        if (answer.status != 200 || !currentCoroutineContext().isActive) return false
        return runCatching { store.writeBody(answer.body, hash, storeID) }.isSuccess
    }

    private suspend fun get(send: Send, url: String, cap: Long): FetchResponse? =
        fetchOrNull { send(Request.Builder().url(url).tag(Cap::class.java, Cap(cap)).build()) }
}
