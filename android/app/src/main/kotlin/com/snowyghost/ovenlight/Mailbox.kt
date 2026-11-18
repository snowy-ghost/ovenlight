package com.snowyghost.ovenlight

import java.io.File
import java.io.IOException
import java.net.Proxy
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * What a mailbox manifest adds to a copy's ([CopyManifest]): its kind (`copy`, `removed` for
 * access ended, `off` for no copy kept for this person, or `starter`), the app's host, the
 * sequence number that stops rollback, a starter's expiry and invite (the ID of the invite it
 * was made for), and where each body is sealed. The formats are the connector's
 * (connector/seal), whose vectors android/core's tests open. [person] is the one it's for, as
 * its whoami names them ([CopyManifest.Companion.person], which reads an empty `userId` as no
 * one): every `off` names the person the computer takes this phone for, and one that names no one
 * isn't decoded.
 */
class MailboxManifest(
    val kind: String, val host: String, val seq: Long, val made: Instant, val expires: Instant?, val invite: String?, val entries: List<Entry>,
    val person: String?,
) {
    class Entry(val body: String, val chunk: String, val key: String) {
        companion object {
            val decoder = ObjectDecoder("MailboxManifest.Entry") { Entry(it.requiredString("body"), it.requiredString("chunk"), it.requiredString("key")) }
        }
    }

    /** Where each body the copy names is sealed, by its SHA-256. */
    val sealedBodies: Map<String, Entry>
        get() = buildMap { for (entry in this@MailboxManifest.entries) if (Mailbox.isName(entry.chunk)) putIfAbsent(entry.body, entry) }

    companion object {
        fun decode(data: ByteArray): MailboxManifest? = runCatching {
            val json = parseJSON(data).jsonObject
            if (json.requiredInt("version") != CopyManifest.VERSION.toLong()) return null
            MailboxManifest(
                json.requiredString("kind"), json.requiredString("host"), json.requiredInt("seq"), json.requiredDate("made"), json.date("expires"),
                json.string("invite"),
                EachDecoded.decode(json.getValue("entries"), Entry.decoder).elements,
                CopyManifest.person(json["whoami"]),
            )
        }.getOrNull()?.takeIf { it.kind != "off" || it.person != null }
    }
}

/**
 * The highest `seq` taken for each manifest, and its relay ETag, kept outside the copy folder:
 * wiping a copy must not let an older one back in. A plain file in noBackupFilesDir, which
 * Ovenlight reads whenever it runs, the phone locked or not.
 */
class MailboxLedger(private val file: File) {
    /** [store]: the data store the copy went into, for a `copy`. Null after a revocation. */
    @Serializable
    data class Record(val seq: Long, val etag: String? = null, val store: String? = null)

    private var records: Map<String, Record>? = null

    /**
     * Every record, or null while the file can't be read: nothing may be taken then, since any
     * `seq` would pass. One that reads but doesn't decode starts over, giving up the check on
     * `seq`s taken before once, which the copies' 30-day age still bounds.
     */
    @Synchronized
    fun read(): Map<String, Record>? {
        records?.let { return it }
        val text = try {
            if (file.exists()) file.readText() else null
        } catch (_: Throwable) {
            // An Error too, as an OutOfMemoryError from an oversized file, which would end the process.
            return null
        }
        return (text?.let { runCatching { json.decodeFromString<Map<String, Record>>(it) }.getOrNull() } ?: emptyMap()).also { records = it }
    }

    @Synchronized
    fun set(record: Record, slot: String) {
        val all = (read() ?: return) + (slot to record)
        records = all
        runCatching { CopyStore.write(file, json.encodeToString(all).toByteArray()) }
    }

    /**
     * As [set], for a revocation: kept only if no higher `seq` is in the ledger by now, checked
     * under its lock. Two revocations of one store may run at once (KeepWarmSession.removing
     * counts them, it doesn't take turns), each having read the ledger before the other wrote,
     * and the later `seq` must stay, or the relay could serve a copy older than it again. Other
     * writers stay plain: a fetch that committed below a revocation leaves its lower `seq`, so the
     * next ask takes the revocation again and the copy goes.
     */
    @Synchronized
    fun raise(record: Record, slot: String) {
        val held = (read() ?: return)[slot]?.seq ?: 0
        if (held <= record.seq) set(record, slot)
    }

    /** Drops the records of push keys that are gone ([PushKeys.slots]): a new key makes a new slot, so theirs never come back. */
    @Synchronized
    fun keep(slots: Set<String>) {
        val all = read() ?: return
        if (all.keys.all { it in slots }) return
        val kept = all.filterKeys { it in slots }
        records = kept
        runCatching { CopyStore.write(file, json.encodeToString(kept).toByteArray()) }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}

/** Fetches a body object, by its name and its body's size. */
private typealias BodyFetch = suspend (chunk: String, size: Long) -> ByteArray?

/**
 * Fetches an app's copy from Pilot Light's mailbox: the manifest, checked for rollback, then its
 * bodies, each checked against its AEAD tag and SHA-256, then [CopyStore.commit]. From Android 15
 * a copy can't be written while the phone is locked, so the relay's objects wait in [staging] as
 * they came, still sealed, and are opened and committed once it's unlocked. They hold nothing the
 * relay doesn't.
 */
class Mailbox(
    /** The relay, ending in a slash. */
    private val relay: String,
    private val send: Send,
    private val store: CopyStore,
    private val ledger: MailboxLedger,
    private val staging: File,
    private val sealing: Sealing,
) {
    /** One app's copy, as this phone keeps it. [start] is the start page's request target: a copy without it is never shown. */
    class Target(val host: String, val storeID: UUID, val start: String, val key: ByteArray, val slot: String)

    enum class Outcome {
        /** The relay has no manifest for this phone: nothing changes, since a 404 never wipes. */
        None,
        Unchanged,
        Updated,

        /** Locked: it waits in staging. */
        Staged,

        /** Access ended: the copy is gone, and the app goes as a 403 `not_invited` takes it. */
        Removed,

        /** No copy is kept for this person any more, or the newest can't be shown here: the copy is gone. */
        Off,

        /** Older than one this phone took, or another person's (see CopyStore.person). */
        Refused,
        Failed,
    }

    suspend fun refresh(target: Target, unlocked: Boolean, now: Instant = Instant.now()): Outcome {
        val records = ledger.read() ?: return Outcome.Failed
        val record = records[target.slot]
        // The ETag says only that the copy here, or the one staged while locked, is that
        // manifest's, so it's asked with only while that copy is still here.
        val etag = (if (unlocked) null else stagedETag(target.storeID))
            ?: record?.etag?.takeIf { record.store == null || (record.store == target.storeID.toString() && store.exists(target.storeID)) }
        val answer = get("v1/box/m/${target.slot}", MAX_OBJECT, etag) ?: return Outcome.Failed
        if (!currentCoroutineContext().isActive) return Outcome.Failed
        return when (answer.status) {
            304 -> Outcome.Unchanged
            404 -> Outcome.None
            // An ETag no request could carry back is none.
            200 -> apply(answer.body, answer.header("ETag")?.takeIf(::isHeaderValue), target, record, unlocked, now, stagedFirst(target.storeID))
            else -> Outcome.Failed
        }
    }

    /** Opens and commits a copy staged while the phone was locked, now that it isn't. What was staged stays only if this was cut short. */
    suspend fun finishStaged(target: Target, now: Instant = Instant.now()): Outcome? {
        val folder = stagingFolder(target.storeID)
        val sealed = runCatching { File(folder, MANIFEST).readBytes() }.getOrNull() ?: return null
        try {
            val records = ledger.read() ?: return Outcome.Failed
            return apply(sealed, stagedETag(target.storeID), target, records[target.slot], unlocked = true, now, stagedFirst(target.storeID))
        } finally {
            if (currentCoroutineContext().isActive) folder.deleteRecursively()
        }
    }

    /**
     * A `removed` or `off` record a wake carried, the same bytes as its manifest object: checked
     * and taken as a fetched one, with no network. Wiping a copy only deletes files, which needs
     * no Keystore key, and the ledger is a plain file.
     */
    suspend fun revoke(record: ByteArray, target: Target, now: Instant = Instant.now()): Outcome {
        val records = ledger.read() ?: return Outcome.Failed
        return apply(record, null, target, records[target.slot], unlocked = false, now, fetch = null)
    }

    /**
     * Whether a wake's record is a `removed` or `off` that [revoke] would take, wiping the copy
     * here: checked before closing a copy on screen for it.
     */
    fun ends(record: ByteArray, target: Target): Boolean {
        val manifest = runCatching { sealing.openManifest(target.key, record) }.getOrNull()?.let(MailboxManifest::decode) ?: return false
        if (Discovery.normalizedHost(manifest.host) != Discovery.normalizedHost(target.host) || manifest.kind != "removed" && manifest.kind != "off") return false
        val records = ledger.read() ?: return false
        return untaken(manifest, records[target.slot]) == null
    }

    /**
     * What a `removed` or `off`, or a copy without this phone's start page, comes to when it isn't
     * taken, or null when it wipes the copy. Its `seq` alone orders it, whatever the clocks, so a
     * computer's clock set back can't keep one out, and once taken it spends that `seq`: a copy
     * that came direct since stays.
     */
    private fun untaken(manifest: MailboxManifest, record: MailboxLedger.Record?): Outcome? {
        val last = record?.seq ?: 0
        if (manifest.seq < last) return Outcome.Refused
        // A `removed` already taken answers again while the app is still shared here, as when
        // Ovenlight was killed before ending access: ending it twice is harmless.
        if (manifest.seq == last && record?.store == null) return if (manifest.kind == "removed") Outcome.Removed else Outcome.Unchanged
        return null
    }

    fun hasStaged(storeID: UUID): Boolean = File(stagingFolder(storeID), MANIFEST).exists()

    /** The store is going, or its copy was revoked: what was staged for it goes too. */
    fun removeStaged(storeID: UUID) {
        stagingFolder(storeID).deleteRecursively()
    }

    /** Deletes the store's copy and what was staged for it. */
    fun deleteCopy(storeID: UUID) {
        store.remove(storeID)
        removeStaged(storeID)
    }

    /** Deletes the store's copy and what was staged for it, with no fetch under way that could bring either back. */
    suspend fun removeCopy(storeID: UUID) = KeepWarmSession.removing(storeID) {
        withContext(Dispatchers.IO) { deleteCopy(storeID) }
    }

    /** Deletes what was staged for stores no app uses, as a removal cut short leaves it. */
    fun sweepStaged(keeping: Set<UUID>) {
        val kept = keeping.map { it.toString().uppercase() }.toSet()
        staging.listFiles()?.filter { it.name !in kept }?.forEach { it.deleteRecursively() }
    }

    private fun stagingFolder(storeID: UUID) = File(staging, storeID.toString().uppercase())

    private fun stagedETag(storeID: UUID): String? =
        if (hasStaged(storeID)) runCatching { File(stagingFolder(storeID), ETAG).readText() }.getOrNull()?.ifEmpty { null } else null

    /** A body object as staged, or else from the relay. */
    private fun stagedFirst(storeID: UUID): BodyFetch {
        val folder = stagingFolder(storeID)
        return { chunk, size -> runCatching { File(folder, chunk).readBytes() }.getOrNull() ?: fetchBody(chunk, size) }
    }

    /** Opens a manifest, checks it against what this phone took before, and applies it. A wake's record has no [fetch], and is never a copy. */
    private suspend fun apply(
        sealed: ByteArray, etag: String?, target: Target, record: MailboxLedger.Record?, unlocked: Boolean, now: Instant, fetch: BodyFetch?,
    ): Outcome {
        val plain = runCatching { sealing.openManifest(target.key, sealed) }.getOrNull() ?: return Outcome.Failed
        val manifest = MailboxManifest.decode(plain)
        if (manifest == null || Discovery.normalizedHost(manifest.host) != Discovery.normalizedHost(target.host)) return Outcome.Failed
        val last = record?.seq ?: 0
        if (manifest.seq < last) return Outcome.Refused
        val slot = target.slot
        val storeID = target.storeID.toString()
        when (manifest.kind) {
            "removed", "off" -> {
                untaken(manifest, record)?.let { return it }
                deleteCopy(target.storeID)
                // A `removed` keeps no ETag, so the next ask isn't a conditional one the relay answers 304.
                ledger.raise(MailboxLedger.Record(manifest.seq, etag.takeIf { manifest.kind != "removed" }), slot)
                return if (manifest.kind == "removed") Outcome.Removed else Outcome.Off
            }
            "copy" -> {
                fetch ?: return Outcome.Refused
                if (manifest.seq == last && record?.store == storeID && store.exists(target.storeID)) {
                    ledger.set(MailboxLedger.Record(manifest.seq, etag, storeID), slot)
                    return Outcome.Unchanged
                }
                val copy = CopyManifest.decode(plain)
                if (copy?.entry(target.start) == null) {
                    // Never shown, and not asked for again until it changes. One without the start page
                    // takes the copy here as an `off` would: the phone holds the newest its slot says, or nothing.
                    val ends = copy != null && untaken(manifest, record) == null
                    if (ends) deleteCopy(target.storeID)
                    ledger.set(MailboxLedger.Record(manifest.seq, etag), slot)
                    return if (ends) Outcome.Off else Outcome.Failed
                }
                // A copy this old would be deleted here, so the relay can't serve it again in
                // place of a newer one: a live app's connector sends a newly made one every 12 hours.
                if (java.time.Duration.between(copy.made, now).toMillis() >= CopyStore.maxAge.inWholeMilliseconds) return Outcome.Refused
                // Only the copies of the person the computer last took this phone for come in, and
                // another's takes the copy here with it (CopyStore.person). The ledger stays.
                if (store.person(target.storeID)?.let { it != copy.person } == true) {
                    deleteCopy(target.storeID)
                    return Outcome.Refused
                }
                if (!unlocked) return if (stage(sealed, etag, copy, manifest.sealedBodies, target)) Outcome.Staged else Outcome.Failed
                // The later of this copy and the same person's here, direct or not, stays.
                if (store.holdsNewer(copy, target.storeID, now)) {
                    ledger.set(MailboxLedger.Record(manifest.seq, etag, storeID), slot)
                    return Outcome.Unchanged
                }
                // Aged from when its computer made it, not when it came: a copy the relay withheld
                // or replays lasts no longer than one fetched from the computer that day would.
                val committed = store.fetching(target.storeID, now) {
                    bring(copy, manifest.sealedBodies, target.storeID, fetch, now) && currentCoroutineContext().isActive &&
                        runCatching { store.commit(plain, minOf(now, copy.made), target.storeID, direct = false, now = now) }.isSuccess
                }
                if (!committed) return Outcome.Failed
                ledger.set(MailboxLedger.Record(manifest.seq, etag, storeID), slot)
                removeStaged(target.storeID)
                return Outcome.Updated
            }
            else -> return Outcome.Failed
        }
    }

    /** A starter copy, opened and kept in a new data store. */
    data class Starter(val storeID: UUID, val expires: Instant)

    /**
     * Brings the invite's starter copy into a new data store, if the connector left one and the
     * link's signing key signed it. Null for a link without one, a 404 (the owner has no Pilot
     * Light, or the connector hasn't sealed it yet), and anything that doesn't check. Only for a
     * claim whose key registered the node: a link for a network already joined is never tested,
     * so its signing key could be anyone's.
     */
    suspend fun openStarter(claim: PendingClaim, now: Instant = Instant.now()): Starter? {
        val invite = claim.invite
        val signingKey = invite.signingKey
        if (claim.registeredNode != true || signingKey == null) return null
        val keyHash = MessageDigest.getInstance("SHA-256").digest(invite.key.toByteArray())
        val (name, key) = runCatching { sealing.starterName(keyHash, invite.host) to sealing.starterKey(keyHash, invite.host) }.getOrNull() ?: return null
        val sealed = get("v1/box/s/$name", MAX_OBJECT)?.takeIf { it.status == 200 }?.body ?: return null
        val plain = runCatching { sealing.openStarter(key, signingKey, sealed) }.getOrNull() ?: return null
        val manifest = MailboxManifest.decode(plain)
        if (manifest == null || !isStarter(manifest, invite)) return null
        val expires = manifest.expires?.takeIf { it.isAfter(now) } ?: return null
        val copy = CopyManifest.decode(plain)?.takeIf { it.entry(KeepWarm.target(invite.appURL)) != null } ?: return null
        // Aged from when its computer made it, as a mailbox copy is, so a relay serving an old one can't
        // stretch it: one already too old to show is no starter, and the join waits for the computer.
        if (java.time.Duration.between(copy.made, now).toMillis() >= CopyStore.maxAge.inWholeMilliseconds) return null
        val storeID = UUID.randomUUID()
        // And due for a fresh copy at once, so the first live load brings the guest's own.
        val fetched = minOf(now.minusMillis(KeepWarm.refreshInterval.inWholeMilliseconds), copy.made)
        val committed = store.fetching(storeID, now) {
            bring(copy, manifest.sealedBodies, storeID, ::fetchBody, now) && runCatching { store.commit(plain, fetched, storeID, names = false, now = now) }.isSuccess
        }
        if (!committed) {
            store.remove(storeID)
            return null
        }
        return Starter(storeID, expires)
    }

    /** Writes each body the copy lacks into the store, opened and checked. */
    private suspend fun bring(copy: CopyManifest, sealed: Map<String, MailboxManifest.Entry>, storeID: UUID, fetch: BodyFetch, now: Instant): Boolean {
        val sizes = copy.entries.groupBy { it.body }.mapValues { (_, entries) -> entries.maxOf { it.size } }
        if (!sizes.keys.all { it in sealed || store.hasBody(it, storeID) }) return false
        store.collect(storeID, copy, now)
        return CopyFetcher.eachBody(sizes.filterKeys { !store.hasBody(it, storeID) }, store) { hash, size -> bringBody(hash, size, sealed.getValue(hash), storeID, fetch) }
    }

    private suspend fun bringBody(hash: String, size: Long, entry: MailboxManifest.Entry, storeID: UUID, fetch: BodyFetch): Boolean {
        val key = runCatching { Base64.getDecoder().decode(entry.key) }.getOrNull()?.takeIf { it.size == 32 } ?: return false
        val sealed = fetch(entry.chunk, size) ?: return false
        val body = runCatching { sealing.openBody(key, sealed) }.getOrNull() ?: return false
        return runCatching { store.writeBody(body, hash, storeID) }.isSuccess
    }

    /**
     * Keeps a manifest and the bodies the store lacks, still sealed, until the phone is unlocked,
     * when [finishStaged] checks it again and commits it. Bodies an earlier try staged stay, so a
     * wake cut short doesn't fetch them again, and a copy staged before stays whole until the new
     * manifest replaces its own. Bodies neither names go first ([dropAbandonedBodies]). A
     * revocation never comes here: [apply] deletes what was staged before it writes anything.
     */
    private suspend fun stage(sealed: ByteArray, etag: String?, copy: CopyManifest, sealedBodies: Map<String, MailboxManifest.Entry>, target: Target): Boolean {
        val storeID = target.storeID
        val folder = stagingFolder(storeID)
        val missing = copy.entries.filter { !store.hasBody(it.body, storeID) }
        if (!missing.all { it.body in sealedBodies }) return false
        dropAbandonedBodies(folder, target, sealedBodies)
        // Each body once, at its largest, as bring counts them, and none an earlier try staged.
        val unstaged = missing.groupBy { it.body }.mapValues { (_, entries) -> entries.maxOf { it.size } }
            .filterKeys { !File(folder, sealedBodies.getValue(it).chunk).exists() }
        if (unstaged.isNotEmpty() && !store.leavesRoom(unstaged.values.sum())) return false
        val wanted = missing.mapNotNull { sealedBodies[it.body]?.chunk }.toSet()
        return try {
            // Every body first, deleting nothing, so a fetch that fails leaves what was staged as it was.
            folder.mkdirs()
            for (entry in missing) {
                val chunk = sealedBodies.getValue(entry.body).chunk
                val file = File(folder, chunk)
                if (file.exists()) continue
                val body = fetchBody(chunk, entry.size)
                if (body == null || !currentCoroutineContext().isActive) return false
                CopyStore.write(file, body)
            }
            val etagFile = File(folder, ETAG)
            if (!etagFile.delete() && etagFile.exists()) return false
            CopyStore.write(File(folder, MANIFEST), sealed)
            folder.listFiles()?.filter { it.name !in wanted && it.name != MANIFEST && it.name != ETAG }?.forEach { it.delete() }
            CopyStore.write(etagFile, (etag ?: "").toByteArray())
            true
        } catch (_: IOException) {
            false
        }
    }

    /**
     * Deletes the staged bodies that neither the complete copy staged here (its manifest, if
     * there is one) nor [incoming] names: those of a stage that failed for a version since
     * replaced, which no unlock would collect.
     */
    private fun dropAbandonedBodies(folder: File, target: Target, incoming: Map<String, MailboxManifest.Entry>) {
        val staged = runCatching { File(folder, MANIFEST).readBytes() }.getOrNull()
            ?.let { runCatching { sealing.openManifest(target.key, it) }.getOrNull() }
            ?.let { MailboxManifest.decode(it)?.sealedBodies }.orEmpty()
        val named = (staged.values + incoming.values).map { it.chunk }.toSet()
        folder.listFiles()?.filter { it.name !in named && it.name != MANIFEST && it.name != ETAG }?.forEach { it.delete() }
    }

    /** A body object, read up to its body's size plus its nonce and tag. */
    private suspend fun fetchBody(chunk: String, size: Long): ByteArray? {
        if (!isName(chunk)) return null
        return get("v1/box/c/$chunk", size + OVERHEAD)?.takeIf { it.status == 200 }?.body
    }

    private suspend fun get(path: String, cap: Long, etag: String? = null): FetchResponse? = fetchOrNull {
        send(
            Request.Builder().url(relay + path).tag(CopyFetcher.Cap::class.java, CopyFetcher.Cap(cap))
                .apply { if (etag != null) header("If-None-Match", etag) }.build(),
        )
    }

    companion object {
        /** A manifest or starter, as the relay takes them. */
        const val MAX_OBJECT = 1L shl 20

        /** A body object's nonce and tag, around its ciphertext. */
        const val OVERHEAD = 12 + 16

        // A staging's files. The manifest marks it complete, and an etag on disk always describes
        // the manifest on disk: [stage] takes the old etag away before it writes a new manifest.
        private const val MANIFEST = "manifest"
        private const val ETAG = "etag"

        /** Whether a request header can carry [text] as it is: OkHttp takes tab and printable ASCII only. */
        fun isHeaderValue(text: String): Boolean = text.isNotEmpty() && text.all { it == '\t' || it in ' '..'~' }

        /**
         * Whether a signed manifest is this invite's starter. The signing key signs every invite's
         * for every host, and anyone holding two links to one app could seal one's starter again
         * under the other's key: only the invite it names tells them apart (docs/protocol.md).
         */
        fun isStarter(manifest: MailboxManifest, invite: InviteLink): Boolean =
            manifest.kind == "starter" && Discovery.normalizedHost(manifest.host) == Discovery.normalizedHost(invite.host) &&
                manifest.invite == invite.invite

        /** An object's name: 16 bytes in unpadded base64url. */
        fun isName(text: String): Boolean = text.length == 22 && text.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }
    }
}

/** Pilot Light's relay, which this phone reaches only over HTTPS, past every proxy. */
object PilotLightRelay {
    const val PRODUCTION = "https://relay.ovenlight.app/"

    /** Debug builds' relay, from the relayURL launch extra (see DebugLaunch), for `wrangler dev`. */
    const val OVERRIDE_KEY = "relayURL"

    fun url(preferences: KeyValueStore, debugBuild: Boolean): String =
        (if (debugBuild) preferences.getString(OVERRIDE_KEY) else null)?.let { if (it.endsWith("/")) it else "$it/" }?.takeIf { it.toHttpUrlOrNull() != null }
            ?: PRODUCTION

    /** The longest a body object's request may take, all told. */
    val bodyWithin = 120.seconds

    /** The longest a manifest or starter's request may take, all told. */
    val objectWithin = 30.seconds

    /**
     * A session straight to the relay, never through the core's proxy or one the phone has set,
     * with no cache, which follows a redirect only to the relay itself over HTTPS and names itself
     * only as Ovenlight, never OkHttp or its version. A request ends after 15 seconds with nothing
     * arriving, and after [bodyWithin] in all for a body object or [objectWithin] for any other
     * (tests set their own), so a relay that sends a byte now and then can't hold a fetch, and the
     * store it's for, for long.
     */
    fun session(relay: String, bodyWithin: Duration = this.bodyWithin, objectWithin: Duration = this.objectWithin): Send {
        val home = relay.toHttpUrl()
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).cache(null).followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).writeTimeout(15, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                val url = chain.request().url
                if (url != chain.call().request().url && !follows(url, home)) throw IOException("a redirect off the relay")
                chain.proceed(chain.request().newBuilder().header("User-Agent", "Ovenlight").build())
            }
            .build()
        val bodies = client.newBuilder().callTimeout(bodyWithin.toJavaDuration()).build()
        val others = client.newBuilder().callTimeout(objectWithin.toJavaDuration()).build()
        return { request -> (if (request.url.encodedPath.startsWith("/v1/box/c/")) bodies else others).fetch(request) }
    }

    fun follows(url: HttpUrl, relay: HttpUrl): Boolean = url.isHttps && url.host == relay.host && url.port == relay.port
}

/**
 * When this phone asks the mailbox: after each look, for apps whose computer didn't answer and
 * whose copy is ten minutes old, and as an app gives up on its computer, only ever for an app
 * whose computer last said it has Pilot Light ([hasPilotLight]). A wake runs [wake]. Copies
 * staged while locked are committed once the phone is unlocked. Main thread only, as
 * KeepWarmSession is; [scope] runs on it.
 */
class MailboxRefresh(
    val mailbox: Mailbox,
    private val keys: PushKeys,
    private val sealing: Sealing,
    private val store: CopyStore,
    private val apps: () -> List<WebApp>,
    /** Takes apps away as a 403 `not_invited` does (GuestManager.accessEnded). */
    private val accessEnded: (List<WebApp>) -> Unit,
    private val scope: CoroutineScope,
    /** The app's computer last said it has Pilot Light (PushRegistration.hasPilotLight), by host. */
    private val hasPilotLight: (String) -> Boolean,
    /** The phone has a network (see TailnetCore.online). */
    private val online: () -> Boolean = { true },
    /** Closes the app's pages, on screen or kept by the pool, as when access ends (GuestManager.closePages). */
    private val closePages: (WebApp) -> Unit = {},
    /** A session for the app's copy from its computer, null while its node isn't there (NodeManager.copySession). */
    private val copySession: (WebApp) -> (() -> Send?)? = { null },
    private val log: (String) -> Unit = {},
) : Starters {
    /** When each store last asked the mailbox, this launch: a 304 or a 404 leaves its copy's time as it was. */
    private val asked = mutableMapOf<UUID, Instant>()

    /** Only apps that keep Keep Warm copies, once this phone made the push key their connector seals copies to. */
    fun target(app: WebApp): Mailbox.Target? {
        if (!KeepWarm.isAvailable(app)) return null
        val key = keys.key(app.host, owner = !app.isShared, create = false) ?: return null
        return Mailbox.Target(app.host, app.dataStoreID, app.copyStartTarget, key, sealing.slotName(sealing.publicKey(key)))
    }

    /** After a node's look: [apps] are the node's, [answered] the hosts that answered. */
    fun afterLook(apps: List<WebApp>, answered: Set<String>, now: Instant = Instant.now()) {
        if (!online()) return
        for (app in apps) if (Discovery.normalizedHost(app.host) !in answered) fetchIfDue(app, now)
    }

    /** Asks for the app's copy unless the one here, or the last ask, came in the last ten minutes. */
    fun fetchIfDue(app: WebApp, now: Instant = Instant.now()) {
        val id = app.dataStoreID
        if (asked[id]?.let { KeepWarmSession.recent(it, now) } == true) return
        if (store.stamp(id, now)?.let { KeepWarmSession.recent(it.fetched, now) } == true) return
        asked[id] = now
        // Null when another fetch held the store: nothing was asked.
        scope.launch { if (fetch(app) == null && asked[id] == now) asked.remove(id) }
    }

    suspend fun fetch(app: WebApp): Mailbox.Outcome? {
        if (!hasPilotLight(app.host)) return null
        val unlocked = !store.isLocked
        // The key is read in the fetch, so a new one (wipe) waits for it to end, or it never starts.
        val (outcome, target) = KeepWarmSession.fetch(app.dataStoreID, scope) { target(app)?.let { mailbox.refresh(it, unlocked) to it } } ?: return null
        handle(outcome, app, target)
        return outcome
    }

    /**
     * A claim of [app], already here, makes its host's push key anew with [rekey]
     * (PushRegistration.renew): every app at the host loses its copy first, and asks its computer
     * for a new one (KeepWarmSession.wipe).
     */
    suspend fun wipe(app: WebApp, rekey: suspend () -> Unit) {
        val host = Discovery.normalizedHost(app.host)
        val sharing = apps().filter { !it.isStarter && Discovery.normalizedHost(it.host) == host }
        KeepWarmSession.wipe(sharing, { it.forEach(closePages) }, mailbox::deleteCopy, copySession, scope, rekey)
    }

    /**
     * The push keys of [hosts] are broken for good (PushKeys.lost): their apps' copies go at once,
     * before a new key takes the place of one, since no revocation could reach them. A copy on
     * screen closes, and a fetch already under way, as another host's while the key sealing them
     * all was made anew, ends before they go again, and each app then asks its computer for a new
     * copy (KeepWarmSession.wipe): a broken key builds no [target], so no mailbox fetch brings
     * one back. Any thread.
     */
    fun lost(hosts: Set<String>) {
        val gone = apps().filter { !it.isStarter && Discovery.normalizedHost(it.host) in hosts }
        if (gone.isEmpty()) return
        gone.forEach { mailbox.deleteCopy(it.dataStoreID) }
        scope.launch { KeepWarmSession.wipe(gone, { it.forEach(closePages) }, mailbox::deleteCopy, copySession, scope) {} }
    }

    /** Commits the copies staged while the phone was locked. */
    suspend fun finishStaged() {
        if (store.isLocked) return
        for (app in apps()) {
            if (!currentCoroutineContext().isActive) return
            if (!mailbox.hasStaged(app.dataStoreID)) continue
            // The key is read in the fetch, as fetch's is.
            val (outcome, target) = KeepWarmSession.fetch(app.dataStoreID, scope) { target(app)?.let { t -> mailbox.finishStaged(t)?.let { it to t } } } ?: continue
            handle(outcome, app, target)
        }
    }

    /**
     * A wake's record, opened with the key of each app that keeps copies: nothing in the wake says
     * which app it's for. A copy on screen or kept by the pool closes first ([closePages]), as when
     * access ends, since the wake may be the only word of it while the phone is offline, unless
     * the record is too old to apply ([Mailbox.ends]). One that applies ends the fetch under way
     * for its store and waits for it (KeepWarmSession.removing): left running, that fetch could
     * hold the store past the wake, or commit an older copy after it. Null when no key opens it,
     * or, for a record that wouldn't apply, while a page still shows the copy or another fetch
     * holds its store (KeepWarmSession.fetch).
     */
    suspend fun revoke(record: ByteArray): Mailbox.Outcome? {
        val apps = apps()
        val (app, target) = withContext(Dispatchers.IO) {
            apps.firstNotNullOfOrNull { app -> target(app)?.takeIf { runCatching { sealing.openManifest(it.key, record) }.isSuccess }?.let { app to it } }
        } ?: return null
        // No copy opens meanwhile: a second open would keep the copy showing, and the record from applying.
        return KeepWarmSession.revoking(app.dataStoreID) {
            val ends = withContext(Dispatchers.IO) { mailbox.ends(record, target) }
            if (ends && KeepWarmSession.isShowing(app.dataStoreID)) {
                closePages(app)
                // An open under way ends first, and what the closed page's copy may still send goes before the fetch (see KeepWarmSession.drop).
                KeepWarmSession.untilClosed(app.dataStoreID)
            }
            // No delete under a page still showing the copy: the fetch refuses one showing.
            val outcome = if (ends && !KeepWarmSession.isShowing(app.dataStoreID)) {
                KeepWarmSession.removing(app.dataStoreID) { withContext(Dispatchers.IO) { mailbox.revoke(record, target) } }
            } else {
                KeepWarmSession.fetch(app.dataStoreID, scope) { mailbox.revoke(record, target) }
            }
            outcome?.also { handle(it, app, target) }
        }
    }

    /**
     * A wake's message: its record ([revoke]), then [backgroundWork] for most of the 10 seconds
     * Firebase gives it (OvenlightMessagingService). The record is taken in [scope], which
     * nothing cancels: a limit that passes meanwhile, the wake's own or Firebase's, ends only the
     * wake's wait for it, and the taking runs on to its end, since a cut before [Mailbox.revoke]
     * returns would lose the record this phone holds. A taking still running when the process
     * dies is lost, and the next mailbox fetch that reaches the relay takes the record, which the
     * relay keeps as the slot's manifest. Whatever cuts the wake short, [rest] has a job finish
     * what didn't fit.
     *
     * Nothing cuts the taking's wait for a copy still opening ([KeepWarmSession.untilClosed]): it
     * has an end (the open's own join, its copy read, AppPage.CLEARING_WAIT and [KeepWarm.drain]),
     * and [KeepWarmSession.revoking] keeps any new open out meanwhile.
     */
    suspend fun wake(record: ByteArray?, rest: () -> Unit) {
        var done = false
        try {
            record?.let { take(it) }
            done = backgroundWork(6.seconds)
        } finally {
            if (!done) rest()
        }
    }

    /** [revoke] in [scope], awaited until the wake is cut (see [wake]). */
    private suspend fun take(record: ByteArray) {
        var cut = false
        val taking = scope.async {
            try {
                revoke(record)
            } catch (e: Exception) {
                // Nothing waits for it any more to see it.
                if (cut && e !is CancellationException) log("mailbox: a wake's record failed after the wake ended: $e")
                throw e
            }
        }
        try {
            taking.await()
        } catch (e: CancellationException) {
            cut = true
            throw e
        }
    }

    /**
     * A wake's work: the staged copies, then every app's copy, mostly 304s, ended after [within].
     * False when that ended it: what's left resumes at the next try.
     */
    suspend fun backgroundWork(within: Duration): Boolean = withTimeoutOrNull(within) {
        finishStaged()
        coroutineScope { for (app in apps()) launch { fetch(app) } }
        true
    } ?: false

    override suspend fun open(claim: PendingClaim): Mailbox.Starter? = withContext(Dispatchers.IO) { mailbox.openStarter(claim) }

    override suspend fun removeCopy(storeID: UUID, unlessShowing: Boolean) {
        if (unlessShowing && KeepWarmSession.isShowing(storeID)) return
        mailbox.removeCopy(storeID)
    }

    /** [opened]: the target the outcome was opened with. */
    private suspend fun handle(outcome: Mailbox.Outcome, app: WebApp, opened: Mailbox.Target) {
        if (outcome in setOf(Mailbox.Outcome.Updated, Mailbox.Outcome.Staged, Mailbox.Outcome.Removed, Mailbox.Outcome.Off, Mailbox.Outcome.Refused)) {
            log("mailbox: ${app.host}: ${outcome.name.lowercase()}")
        }
        // As a 403 `not_invited` ends access. An app of the owner's own only loses its copy. A
        // `removed` opened with a key a claim of the app made anew since (PushRegistration.renew)
        // came before that claim, and ends nothing.
        if (outcome != Mailbox.Outcome.Removed || !app.isShared) return
        if (withContext(Dispatchers.IO) { target(app) }?.slot == opened.slot) accessEnded(listOf(app))
    }
}
