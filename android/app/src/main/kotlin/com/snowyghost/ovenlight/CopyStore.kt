package com.snowyghost.ovenlight

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.security.KeyStoreException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * A member's copy of an app, as the connector answers `GET /__ovenlight/copy`: what the app
 * answered each path this person's devices used. Bodies are fetched by their SHA-256 from
 * `/__ovenlight/copy/<sha256>`.
 */
data class CopyManifest(
    val version: Int,
    val made: Instant,
    val entries: List<Entry>,
    /** The ID of the person the connector built the copy for, as its whoami names them ([CopyManifest.Companion.person]). */
    val person: String? = null,
    /** How long the copy may show after it came, as its `maxAge` sets it ([CopyManifest.Companion.maxAge]). */
    val maxAge: Duration = CopyStore.maxAge,
) {
    data class Entry(val path: String, val status: Int, val headers: Map<String, String>, val body: String, val size: Long) {
        companion object {
            val decoder = ObjectDecoder("CopyManifest.Entry") { fields ->
                val headers = fields["headers"] as? JsonObject ?: throw SerializationException("headers")
                Entry(
                    fields.requiredString("path"), Math.toIntExact(fields.requiredInt("status")),
                    headers.mapValues { (name, _) -> headers.requiredString(name) }.filter { (name, value) -> name.lowercase() in copiedHeaders && value.none(::splitsAReply) },
                    fields.requiredString("body"), fields.requiredInt("size"),
                )
            }
        }
    }

    fun entry(target: String): Entry? = entries.firstOrNull { it.path == target }

    companion object {
        /** The format this build reads. A newer one is ignored, and the copy on hand kept. */
        const val VERSION = 1

        /** What a copy may hold, on top of the connector's own limits. */
        const val MAX_BODY = 8L shl 20
        const val MAX_TOTAL = 64L shl 20

        /**
         * The most entries a copy may hold: the connector writes one for each path it keeps,
         * `maxRequests` (256) and the start page, so 257, and 300 leaves a margin.
         */
        const val MAX_ENTRIES = 300

        /** A control character other than a tab: a header value holding one would split the reply it is written into. */
        private fun splitsAReply(c: Char): Boolean = c != '\t' && Character.getType(c) == Character.CONTROL.toInt()

        /**
         * The headers a copy keeps, as the connector picks them (`copiedHeaders` and a
         * redirect's Location, connector/internal/copies): what a body is, and the security
         * headers the app chose. Never a cookie.
         */
        val copiedHeaders = setOf(
            "content-type", "content-language", "content-security-policy", "x-content-type-options", "x-frame-options", "referrer-policy",
            "permissions-policy", "cross-origin-opener-policy", "cross-origin-embedder-policy", "cross-origin-resource-policy", "location",
        )

        /**
         * Decodes and checks a manifest: a known version, and a copy no larger than a copy may
         * be, in bytes or entries. An entry this build can't use (a path off the app's own origin, a status a copy
         * doesn't keep, a body that isn't a hash or is too large, a path seen before) is left
         * out, and costs only itself. A manifest holding a number no double holds is none, as on
         * the iPhone, which writes its whoami again ([numbersFitDoubles]).
         */
        fun decode(data: ByteArray): CopyManifest? = runCatching { parseJSON(data).jsonObject }.getOrNull()?.let { decode(it) }

        /**
         * The person a copy's or a mailbox manifest's whoami names, by their ID (`userId`): null
         * for none, one that isn't a string, or an empty one, which names no one, as whoami reads
         * it ([GuestProbe.userID]).
         */
        fun person(whoami: JsonElement?): String? = (whoami as? JsonObject)?.string("userId")?.takeIf { it.isNotEmpty() }

        /**
         * The limit a manifest's `maxAge` sets, in whole seconds: [CopyStore.maxAge] when it's
         * missing or null, and no more than that when it's larger. Null for any other value, 0 or
         * less, a fraction, a string, a bool or a number past 64 bits, and the manifest is none.
         */
        fun maxAge(json: JsonObject): Duration? {
            if (json["maxAge"] == null || json["maxAge"] is JsonNull) return CopyStore.maxAge
            val seconds = json.int("maxAge")?.takeIf { it > 0 } ?: return null
            return minOf(seconds.seconds, CopyStore.maxAge)
        }

        /** [decode] of a manifest already parsed, as `copy.json` holds it. */
        fun decode(json: JsonObject): CopyManifest? {
            if (!json.numbersFitDoubles()) return null
            val maxAge = maxAge(json) ?: return null
            val manifest = runCatching {
                CopyManifest(
                    Math.toIntExact(json.requiredInt("version")), json.requiredDate("made"), EachDecoded.decode(json.getValue("entries"), Entry.decoder).elements,
                    person(json["whoami"]), maxAge,
                )
            }.getOrNull()?.takeIf { it.version == VERSION && it.entries.size <= MAX_ENTRIES } ?: return null
            val paths = mutableSetOf<String>()
            val entries = manifest.entries.filter { entry ->
                entry.path.startsWith("/") && !entry.path.startsWith("//") && entry.status in 200..399 &&
                    isHash(entry.body) && entry.size in 0..MAX_BODY && paths.add(entry.path)
            }
            return manifest.copy(entries = entries).takeIf { entries.sumOf { it.size } <= MAX_TOTAL }
        }

        /** As the connector and the iPhone write a time: RFC 3339 in UTC, whole seconds. */
        fun formatDate(instant: Instant): String = instant.truncatedTo(ChronoUnit.SECONDS).toString()

        fun isHash(text: String): Boolean = text.length == 64 && text.all { it in '0'..'9' || it in 'a'..'f' }

        fun sha256(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    }
}

/**
 * Seals a copy's files on the phone, each under its store and its own name, so a file read
 * back is the one written there and nothing else: AES-GCM, with that name as associated data.
 */
interface CopySeal {
    /** [plain] sealed under [name]. Throws a [GeneralSecurityException] while the key refuses, and while there's none. */
    fun seal(plain: ByteArray, name: String): ByteArray

    /** The file's contents. Throws while the key refuses, and for a file this key didn't seal under [name]. */
    fun open(sealed: ByteArray, name: String): ByteArray

    /** Whether the phone is locked, when the key refuses until it's unlocked. */
    val isLocked: Boolean

    /** A new key in place of the one there was: nothing sealed before opens again. */
    fun newKey()

    /** Whether a key this seal no longer uses is still here, as one made before an update: nothing sealed under it opens. */
    val hasOldKey: Boolean get() = false

    companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val NONCE = 12
        const val TAG_BITS = 128

        fun sealed(cipher: Cipher, plain: ByteArray, name: String): ByteArray {
            cipher.updateAAD(name.toByteArray())
            return cipher.iv + cipher.doFinal(plain)
        }

        fun opened(cipher: (GCMParameterSpec) -> Cipher, sealed: ByteArray, name: String): ByteArray {
            require(sealed.size > NONCE)
            val decrypting = cipher(GCMParameterSpec(TAG_BITS, sealed, 0, NONCE))
            decrypting.updateAAD(name.toByteArray())
            return decrypting.doFinal(sealed, NONCE, sealed.size - NONCE)
        }
    }
}

/**
 * The phone's seal: an AES-256 key in Android Keystore. From Android 15 the key works only
 * while the phone is unlocked, as the iPhone's copies are readable only then, and a phone
 * without a screen lock counts as unlocked, as an iPhone without a passcode does. Below 15 the
 * key has no such limit, so a copy is kept as the app's own files are, readable from the first
 * unlock after a restart. Android advises the limit only from 15: Android 12 to 14 can't make
 * or use such a key without a screen lock, delete it when the screen lock is removed, and keep
 * refusing it after a face or trust-agent unlock. Only [CopyStore] makes the key, once every
 * copy sealed under the one before has gone. A key keeps its limits through an update to 15,
 * so each kind has its own alias: the first launch after the update finds the old key, and
 * every copy goes as an unlocked-only key takes its place. Pilot Light's push keys are sealed
 * under a key of their own with no lock limit (see OvenlightApp).
 */
class KeystoreSeal(
    private val keyguard: KeyguardManager,
    /** The key's alias, the unlocked-only kind's with `-unlocked` after it. */
    private val alias: String = "keep-warm-copies",
    /** Whether the key works only while the phone is unlocked (see the class). */
    private val unlockedOnly: Boolean = Build.VERSION.SDK_INT >= 35,
) : CopySeal {

    override fun seal(plain: ByteArray, name: String): ByteArray {
        val cipher = Cipher.getInstance(CopySeal.TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        return CopySeal.sealed(cipher, plain, name)
    }

    override fun open(sealed: ByteArray, name: String): ByteArray =
        CopySeal.opened({ Cipher.getInstance(CopySeal.TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key(), it) } }, sealed, name)

    /** False below Android 15, where the key works while the phone is locked. */
    override val isLocked: Boolean get() = unlockedOnly && keyguard.isDeviceLocked

    /** Replaces the key, and with it a key Keystore can no longer use. The other kind's goes too. */
    override fun newKey() {
        keyStore().deleteEntry(alias(!unlockedOnly))
        val spec = KeyGenParameterSpec.Builder(alias(unlockedOnly), KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUnlockedDeviceRequired(unlockedOnly)
            .build()
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
    }

    /** The other kind's key: after an update to Android 15, the one made before it. */
    override val hasOldKey: Boolean get() = keyStore().containsAlias(alias(!unlockedOnly))

    private fun key(): SecretKey = keyStore().getKey(alias(unlockedOnly), null) as? SecretKey ?: throw MissingKeyException()

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    /** Each kind of key under its own name (see the class). */
    private fun alias(unlockedOnly: Boolean) = if (unlockedOnly) "$alias-unlocked" else alias
}

/** The seal has no key in Keystore: none made yet, or one gone. Keystore's own refusals, passing ones among them, are other InvalidKeyExceptions. */
class MissingKeyException : InvalidKeyException("no key")

/** Whether Keystore says this refusal may pass, which it can say from Android 13: the seal's key isn't broken then. */
fun Throwable.mayPass(): Boolean =
    Build.VERSION.SDK_INT >= 33 && generateSequence(this) { it.cause }.any { it is KeyStoreException && it.isTransientFailure }

/** This launch, as [Refusals] tells it from the one before. */
internal val THIS_LAUNCH = UUID.randomUUID().toString()

/**
 * Whether a seal's key is broken by a refusal that isn't the lock's: at once when it's gone or
 * invalid for good, and from Android 13 unless Keystore says it may pass. Below that, where Keystore can't say, only once a refusal came in
 * an earlier launch too, so one passing fault replaces no key: [file] keeps the launch that was
 * refused until the key works again ([worked]).
 */
internal class Refusals(private val file: File, private val launch: String) {
    /** Whether [file] may be there, so a key that works costs no look at it after the first. */
    private var marked = true

    @Synchronized
    fun broken(refusal: Throwable): Boolean {
        if (refusal is MissingKeyException || refusal is KeyPermanentlyInvalidatedException) return true
        if (Build.VERSION.SDK_INT >= 33) return !refusal.mayPass()
        val before = runCatching { file.readText() }.getOrNull()
        if (before != null && before != launch) return true
        if (before == null) runCatching { CopyStore.write(file, launch.toByteArray()) }
        marked = true
        return false
    }

    @Synchronized
    fun worked() {
        if (marked) {
            file.delete()
            marked = false
        }
    }
}

/**
 * The copies on this phone, one per app's data store: a copy is part of what the app keeps
 * here, so it lives and dies with the store. Each is a folder named after the store, holding
 * `copy.json` (the manifest as fetched, and when) and its bodies by hash, each sealed by
 * [seal]. The folder is in noBackupFilesDir, out of backups and out of the cache Android empties
 * when it needs room. Beside it, `people` keeps whom each store's computer takes this phone for
 * ([person]).
 */
class CopyStore(val root: File, private val seal: CopySeal, launch: String = THIS_LAUNCH) {
    /** Beside [root], whose folders the sweep owns. */
    private val refusals = Refusals(File(root.parentFile, "${root.name}.refused"), launch)

    /** What [warm] read, by store, and what commits and removals since have said: all [stamp] reads. */
    private val stamps = ConcurrentHashMap<UUID, Known>()

    /** Each store's [person] once read, empty for none, so a look on the main thread reads no file ([warm] fills it). */
    private val persons = ConcurrentHashMap<UUID, String>()

    /** Stores made since launch, which [sweep] leaves: one is filled before its app names it. */
    private val made = ConcurrentHashMap.newKeySet<UUID>()

    /** Counts changes to what [stamp] says, so tiles drawn before [warm] finished draw again. */
    private val mutableStamped = MutableStateFlow(0)
    val stamped: StateFlow<Int> = mutableStamped

    /**
     * One lock per store, held by [commit] from its check to its rename, by [remove] (and so [removeAll]), and by
     * [discard] and [warm] from comparing to deleting: a copy file read and found wanting is deleted only
     * while it is still the one on disk. [collect] reads the copy under it, so [opened] runs inside it and takes
     * only [Refusals]' monitor there. [stamp] takes none.
     */
    private val locks = ConcurrentHashMap<UUID, Any>()

    private inline fun <T> locked(storeID: UUID, work: () -> T): T = synchronized(locks.computeIfAbsent(storeID) { Any() }, work)

    /**
     * The free space where copies go, which a copy's bodies must leave as a download must ([PageDownloads.FREE_SPACE_FLOOR]),
     * measured as [DownloadShelf.freeBytes] measures it: what's free now. StorageManager's allocatable bytes count caches
     * Android could clear, which a copy's plain writes never ask it to. A test swaps it.
     */
    @SuppressLint("UsableSpace")
    var freeBytes: () -> Long = { root.apply { mkdirs() }.usableSpace }

    /** Whether [bytes] more leave the floor free. */
    fun leavesRoom(bytes: Long): Boolean = freeBytes() - bytes >= PageDownloads.FREE_SPACE_FLOOR

    /** How many fetches may be writing to each store (see [fetching]): no age expiry takes one meanwhile. */
    private val fetches = ConcurrentHashMap<UUID, Int>()

    /**
     * Runs [work], a fetch that may write to the store, with no age expiry taking the store
     * meanwhile: it would take the bodies brought so far, or the copy just committed. Once the
     * last one ends, failed or cancelled too, a copy aged at [now] goes whole, as [warm] would
     * take it, read from disk first when not known yet. One that can't be read, as while the phone
     * is locked, goes at the first fetch end or [warm] after it opens. One fetched after [now] is
     * a later fetch's, left for it or [warm], which still takes one fetched while the clock ran
     * ahead. Nothing there suspends, so a cancelled fetch gets there too.
     */
    suspend fun <T> fetching(storeID: UUID, now: Instant = Instant.now(), work: suspend () -> T): T {
        fetching(storeID, true)
        try {
            return work()
        } finally {
            fetching(storeID, false)
            readStamp(storeID, now)
            // Under the store's lock, so no fetch commits between the look and the removal.
            locked(storeID) { if ((stamps[storeID] as? Known.Copy)?.stamp?.fetched?.isAfter(now) != true) expireIfAged(storeID, now) }
        }
    }

    /**
     * Counts a fetch under way for the store, off the main thread: the store's lock may be held across
     * file work. With [under] false it ends one, as for a copy on screen (KeepWarmSession.showing), and takes
     * no lock, since a count that falls late only delays a deletion.
     */
    fun fetching(storeID: UUID, under: Boolean) {
        if (under) locked(storeID) { fetches.merge(storeID, 1, Int::plus) } else fetches.computeIfPresent(storeID) { _, count -> (count - 1).takeIf { it > 0 } }
    }

    /**
     * Deletes a copy too old to show, as [discard] does, unless a fetch may be writing to the
     * store: it then stays whole until the last fetch ends ([fetching]).
     */
    private fun expire(storeID: UUID, sealed: ByteArray) = locked(storeID) { if (fetches[storeID] == null) discard(storeID, sealed) }

    /** Held by a seal the key refused while it tries again, and makes a new key (see [sealed]), and by [warm] as it replaces an old key. Taken before any store's lock. */
    private val rekeying = Any()

    /** [warm] has looked for an old key this launch, and replaced any, under [rekeying]. */
    private var oldKeyChecked = false

    private fun know(storeID: UUID, known: Known) {
        if (stamps.put(storeID, known) != known) mutableStamped.update { it + 1 }
    }

    /** When a copy was made, when this phone brought it, whom it was built for, and how long it may show after it came ([CopyManifest.maxAge]). */
    data class Stamp(val made: Instant, val fetched: Instant, val person: String?, val maxAge: Duration = CopyStore.maxAge)

    private sealed interface Known {
        data class Copy(val stamp: Stamp) : Known

        data object None : Known
    }

    /** Read once and never changed, so it goes between threads as it is. */
    class Copy(val manifest: CopyManifest, val whoami: JsonObject, private val directory: File, private val open: (ByteArray, String) -> ByteArray) {
        fun body(entry: CopyManifest.Entry): ByteArray? = runCatching { open(File(directory, entry.body).readBytes(), sealedName(directory, entry.body)) }.getOrNull()
    }

    fun directory(storeID: UUID): File = File(root, storeID.toString().uppercase())

    private fun copyFile(storeID: UUID) = File(directory(storeID), COPY_FILE)

    /** Outside every store's folder, so no removal of a copy takes it. */
    private val people = File(root.parentFile, "people")

    /** Whether the phone is locked, so a copy can't be written now (see [CopySeal.isLocked]). */
    val isLocked: Boolean get() = seal.isLocked

    /** What the key opens: an open is the key working, as a seal is ([Refusals]). */
    private fun unsealed(sealed: ByteArray, name: String): ByteArray = seal.open(sealed, name).also { refusals.worked() }

    /** A copy file as read from disk, and opened. */
    private class Opened(val sealed: ByteArray, val plain: ByteArray)

    /**
     * The store's copy file opened, or null: none, one this seal didn't make, or one the key
     * refuses to open. A refusal deletes nothing: the phone may be locked, and a broken key is
     * replaced by the next seal ([sealed]).
     */
    private fun opened(storeID: UUID): Opened? {
        val sealed = runCatching { copyFile(storeID).readBytes() }.getOrNull() ?: return null
        return try {
            Opened(sealed, unsealed(sealed, sealedName(directory(storeID), COPY_FILE)))
        } catch (_: AEADBadTagException) {
            // Not sealed here (a key that refuses fails before it reads a byte): its bodies won't
            // open either, and a fetch would count them as here.
            discard(storeID, sealed)
            null
        } catch (_: Exception) {
            null
        }
    }

    /** Deletes the store's copy and its bodies, if [sealed] is still its copy file, not one a commit put in place since. */
    private fun discard(storeID: UUID, sealed: ByteArray) = locked(storeID) {
        if (runCatching { copyFile(storeID).readBytes() }.getOrNull()?.contentEquals(sealed) == true) remove(storeID)
    }

    /**
     * The store's copy, unless there's none, it's too old, which is then deleted, or it was built
     * for someone other than the person this phone is at its computer ([person]).
     */
    fun copy(storeID: UUID, now: Instant = Instant.now()): Copy? {
        val opened = opened(storeID) ?: return null
        // One level above the manifest, which commit read to [MAX_JSON_DEPTH].
        val file = runCatching { parseJSON(opened.plain, MAX_JSON_DEPTH + 1).jsonObject }.getOrNull() ?: return null
        val fetched = file.date("fetched") ?: return null
        val raw = file["manifest"] as? JsonObject ?: return null
        val manifest = CopyManifest.decode(raw) ?: return null
        // For a copy warm couldn't read yet: a commit or removal meanwhile knows better. An aged
        // one too, so one a fetch keeps goes when it ends.
        val stamp = Stamp(manifest.made, fetched, manifest.person, manifest.maxAge)
        if (stamps.putIfAbsent(storeID, Known.Copy(stamp)) == null) mutableStamped.update { it + 1 }
        if (!young(stamp, now)) {
            expire(storeID, opened.sealed)
            return null
        }
        if (person(storeID)?.let { it != manifest.person } == true) return null
        return Copy(manifest, raw["whoami"] as? JsonObject ?: JsonObject(emptyMap()), directory(storeID), ::unsealed)
    }

    /**
     * When the store's copy was made and fetched, if it has one young enough to show: from what
     * [warm] read and what commits and removals since have said, never from disk, since tiles
     * draw from it on the main thread.
     */
    fun stamp(storeID: UUID, now: Instant = Instant.now()): Stamp? =
        (stamps[storeID] as? Known.Copy)?.stamp?.takeIf { young(it, now) }

    /**
     * The same as [stamp], read from disk first when it isn't known yet, so a copy [warm] hasn't
     * read never passes for none, as for an app opened before the launch's warm is done. Off the
     * main thread.
     */
    fun readStamp(storeID: UUID, now: Instant = Instant.now()): Stamp? {
        if (stamps[storeID] == null) {
            // A commit or removal meanwhile knows better.
            (read(storeID, now) as? Known.Copy)?.let { if (stamps.putIfAbsent(storeID, it) == null) mutableStamped.update { count -> count + 1 } }
        }
        return stamp(storeID, now)
    }

    /**
     * Reads the stamp of each store not read yet from disk, off the main thread, as Ovenlight
     * comes to the front, and deletes what is too old: a copy fetched longer ago than its age
     * ([Stamp.maxAge]), and a store whose every file is older than the longest age ([maxAge]), such
     * as the bodies of a fetch cut off before its commit, or a copy the key no longer opens. A copy
     * that can't be read yet (from Android 15 it opens only while the phone is unlocked, and below
     * that from the first unlock after a restart) counts as none, its files' dates alone aging it,
     * until it opens: at the next warm, a commit, or [copy]. After an update
     * that left an old key, every copy goes, as none opens again, and a new key takes its place,
     * as for a broken key ([sealed]). Only an OS update leaves one, and it restarts Ovenlight, so
     * that's looked for once per launch: each look asks Keystore.
     */
    fun warm(now: Instant = Instant.now()) {
        synchronized(rekeying) {
            if (!oldKeyChecked) {
                runCatching {
                    if (seal.hasOldKey) {
                        removeAll()
                        seal.newKey()
                    }
                    oldKeyChecked = true
                }
            }
        }
        root.listFiles()?.forEach { folder ->
            val id = runCatching { UUID.fromString(folder.name) }.getOrNull() ?: return@forEach
            // A commit or removal meanwhile knows better.
            val known = stamps[id] ?: read(id, now)?.also { stamps.putIfAbsent(id, it) }
            // Off the main thread, so a look finds it held.
            person(id)
            // A fetch under way has the store to itself, and its commit waits for the lock.
            locked(id) {
                if (fetches[id] != null) return@locked
                val aged = known is Known.Copy && !young(known.stamp, now) && stamps[id] == known
                if (aged || folder.walk().all { java.time.Duration.between(Instant.ofEpochMilli(it.lastModified()), now).toMillis() >= maxAge.inWholeMilliseconds }) remove(id)
            }
        }
        mutableStamped.update { it + 1 }
    }

    /**
     * The store's stamp as its copy file says, or null while the file can't be opened yet, as while
     * the phone is locked. An aged copy goes now ([expire]), or stays known by its stamp, so one a
     * fetch keeps goes by the same age when it ends.
     */
    private fun read(storeID: UUID, now: Instant): Known? {
        val opened = opened(storeID) ?: return if (exists(storeID)) null else Known.None
        // What `copy.json`, which [commit] checked whole, says of the dates and the person, read as
        // [CopyManifest.decode] reads them: none of its entries.
        val file = runCatching { parseJSON(opened.plain, MAX_JSON_DEPTH + 1).jsonObject }.getOrNull()
        val manifest = (file?.get("manifest") as? JsonObject)?.takeIf { it.int("version") == CopyManifest.VERSION.toLong() }
        val made = manifest?.date("made")
        val fetched = file?.date("fetched")
        val maxAge = manifest?.let(CopyManifest::maxAge)
        if (made == null || fetched == null || maxAge == null) return Known.None
        val stamp = Stamp(made, fetched, CopyManifest.person(manifest["whoami"]), maxAge)
        if (!young(stamp, now)) expire(storeID, opened.sealed)
        return Known.Copy(stamp)
    }

    /** Whether the store has a copy, readable or not yet. */
    fun exists(storeID: UUID): Boolean = copyFile(storeID).exists()

    fun hasBody(hash: String, storeID: UUID): Boolean = File(directory(storeID), hash).exists()

    /** Keeps a body, after checking it is what its hash names. */
    fun writeBody(data: ByteArray, hash: String, storeID: UUID) {
        require(CopyManifest.sha256(data) == hash && data.size <= CopyManifest.MAX_BODY) { "not the body its hash names" }
        making(storeID)
        write(File(directory(storeID), hash), sealed(data, storeID, hash))
    }

    /**
     * Makes [manifest] the store's copy, fetched at [fetched]: its bodies must all be here, and it
     * must be built for the person this phone is at its computer ([person]), once one is known:
     * the first copy names them. One from the computer ([direct]) is its current build, and
     * replaces the one here; one from the mailbox mustn't be older than it ([holdsNewer] at [now],
     * as a mailbox copy's [fetched] is its `made`, which may be days before). With none
     * yet, it names them unless [names] is false, as for a starter: its claim may settle to the
     * person this phone already is, which the first whoami says. Bodies it doesn't name then go,
     * once no other fetch is under way: one may have written or counted on a body for a copy it
     * hasn't saved yet. Each caller commits from its own [fetching], and a later commit takes
     * what this one leaves.
     */
    fun commit(manifest: ByteArray, fetched: Instant, storeID: UUID, direct: Boolean = true, names: Boolean = true, now: Instant = Instant.now()) {
        val decoded = CopyManifest.decode(manifest)
        val file = """{"fetched":"${CopyManifest.formatDate(fetched)}","manifest":""".toByteArray() + manifest + "}".toByteArray()
        val sealedFile = sealed(file, storeID, COPY_FILE)
        locked(storeID) {
            require(decoded != null && decoded.entries.all { hasBody(it.body, storeID) }) { "not a whole copy" }
            val person = person(storeID)
            require(person == null || person == decoded.person) { "another person's" }
            require(direct || !holdsNewer(decoded, storeID, now)) { "older than the same person's copy here" }
            making(storeID)
            write(copyFile(storeID), sealedFile)
            know(storeID, Known.Copy(Stamp(decoded.made, fetched.truncatedTo(ChronoUnit.SECONDS), decoded.person, decoded.maxAge)))
            // Never over a whoami written meanwhile.
            if (names && person == null) decoded.person?.let { id ->
                people.mkdirs()
                runCatching { Files.write(personFile(storeID).toPath(), id.toByteArray(), StandardOpenOption.CREATE_NEW) }.onSuccess { persons[storeID] = id }
            }
            collectLocked(storeID, decoded.entries.map { it.body }.toSet())
        }
    }

    /**
     * Before a fetch brings [manifest]'s bodies: deletes those neither it nor the copy here
     * names, as Mailbox.stage does its own, so failed fetches of a changing copy leave one
     * copy's worth at most. Never while the copy here can't be read.
     */
    fun collect(storeID: UUID, manifest: CopyManifest, now: Instant) = locked(storeID) {
        // Read under the lock that deletes, so a copy another fetch commits meanwhile keeps its bodies.
        val copy = copy(storeID, now)
        if (copy == null && exists(storeID)) return@locked
        collectLocked(storeID, (manifest.entries + copy?.manifest?.entries.orEmpty()).map { it.body }.toSet())
    }

    /** Deletes the bodies [named] leaves out, once no other fetch is under way: one may have written or counted on them. */
    private fun collectLocked(storeID: UUID, named: Set<String>) {
        if ((fetches[storeID] ?: 0) > 1) return
        val kept = named + COPY_FILE
        directory(storeID).listFiles()?.filter { it.name !in kept }?.forEach { it.delete() }
    }

    /**
     * Whether the store holds a copy a mailbox copy mustn't replace: the same person's, made after
     * it, or after it came if that's sooner, from the computer or the mailbox. From its stamp, read
     * from disk when not known yet ([readStamp]), so a copy [warm] hasn't read still holds back an
     * older one. Off the main thread.
     */
    fun holdsNewer(copy: CopyManifest, storeID: UUID, now: Instant): Boolean =
        readStamp(storeID, now)?.takeIf { it.person == copy.person }?.let { minOf(it.made, it.fetched).isAfter(copy.made) } == true

    /** Whether the store's copy, as [warm] read it or a commit since said, is past its age ([young]). */
    fun hasAged(storeID: UUID, now: Instant = Instant.now()): Boolean =
        (stamps[storeID] as? Known.Copy)?.let { !young(it.stamp, now) } == true

    /** Deletes the store's copy if it is past its age, as [warm] does, unless a fetch may be writing to it. Off the main thread. */
    fun expireIfAged(storeID: UUID, now: Instant) = locked(storeID) {
        if (fetches[storeID] == null && hasAged(storeID, now)) remove(storeID)
    }

    fun remove(storeID: UUID) = locked(storeID) {
        directory(storeID).deleteRecursively()
        know(storeID, Known.None)
    }

    /**
     * The ID of the person the store's computer last took this phone for, or null before any said:
     * its last whoami ([see]), or before any, the first copy that came. No copy changes it after
     * that: without the computer's clock nothing tells a mailbox copy made before a move from one
     * made after a move back, and a direct one could have been made before a move its whoami since
     * told of. Only that person's copies come in or open. Kept outside the copies, unsealed, so a
     * removal of the copy keeps it, until the store goes. An empty file, the first copy's
     * create-only write cut short, is none.
     */
    fun person(storeID: UUID): String? =
        persons.computeIfAbsent(storeID) { runCatching { personFile(storeID).readText() }.getOrNull().orEmpty() }.ifEmpty { null }

    /**
     * The store's computer takes this phone for [person] now, as its whoami says (see [person]).
     * True when it took it for someone else before, as after a move: the copy here is theirs.
     */
    fun see(person: String, storeID: UUID): Boolean = locked(storeID) {
        val before = person(storeID)
        if (before == person) return false
        // Taken for them even when the record can't be written, as on a full disk: the copy here is another person's.
        runCatching { write(personFile(storeID), person.toByteArray()) }
        persons[storeID] = person
        before != null
    }

    /**
     * Clear App Data moves [from]'s record to [to], the new store, which no app names yet: noted
     * as made since launch first, so a sweep that read the apps before keeps it.
     */
    fun carryPerson(from: UUID, to: UUID) {
        val person = person(from) ?: return
        made.add(to)
        see(person, to)
    }

    /** Deletes whom the store's computer took this phone for, as its app goes (see [person]). */
    fun removePerson(storeID: UUID) {
        personFile(storeID).delete()
        persons.remove(storeID)
    }

    private fun personFile(storeID: UUID) = File(people, storeID.toString().uppercase())

    /** Notes a store as made since launch, before its folder is. */
    private fun making(storeID: UUID) {
        if (!directory(storeID).exists()) made.add(storeID)
    }

    /** Deletes the copies of stores no app uses any more, and whom their computers took this phone for, but for stores made since launch. */
    fun sweep(keeping: Set<UUID>) {
        listOf(root, people).flatMap { it.listFiles().orEmpty().asList() }.forEach { folder ->
            val id = runCatching { UUID.fromString(folder.name) }.getOrNull()
            if (id == null) {
                // A record's write under way is under its store's lock: only one a crash left goes.
                val store = runCatching { UUID.fromString(folder.name.substringBefore('.')) }.getOrNull()
                if (store == null) folder.deleteRecursively() else locked(store) { folder.deleteRecursively() }
            } else if (id !in keeping && id !in made) {
                locked(id) {
                    folder.deleteRecursively()
                    know(id, Known.None)
                    persons.remove(id)
                }
            }
        }
    }

    /**
     * [plain] sealed as the store's file [name]. A fetch runs only while Ovenlight is in use, so
     * a key refused twice, and not for the lock or a refusal that may pass ([Refusals]), is
     * missing (as before the first copy) or broken for good (as KeyMint leaves one after a
     * firmware update). Then every copy goes, since none can be read again and a fetch
     * would count their bodies as here, and a new key takes its place: the next fetch brings
     * every body again. The second try waits for any new key
     * another seal is making, so the bodies sealed at once share one.
     */
    private fun sealed(plain: ByteArray, storeID: UUID, name: String): ByteArray {
        val under = sealedName(directory(storeID), name)
        try {
            return seal.seal(plain, under).also { refusals.worked() }
        } catch (_: GeneralSecurityException) {
        }
        synchronized(rekeying) {
            try {
                return seal.seal(plain, under).also { refusals.worked() }
            } catch (refusal: GeneralSecurityException) {
                // The lock's refusal: Keystore's own word for it (which some phones also give after
                // a face unlock), or any refusal while the phone is locked. Or one that may pass.
                if (refusal is UserNotAuthenticatedException || seal.isLocked || !refusals.broken(refusal)) throw refusal
            }
            removeAll()
            seal.newKey()
            return seal.seal(plain, under).also { refusals.worked() }
        }
    }

    /** Every copy goes, each store under its lock, so a commit under way is never cut in half. */
    private fun removeAll() {
        root.listFiles()?.forEach { folder ->
            val id = runCatching { UUID.fromString(folder.name) }.getOrNull()
            if (id == null) folder.deleteRecursively() else remove(id)
        }
    }

    /**
     * Whether a copy may still show: fetched less than its [Stamp.maxAge] ago. One fetched while
     * the clock ran more than a day ahead isn't, or it would outlive its age by the difference
     * once the clock is set back. Less is allowed, so a small correction keeps a copy, which can
     * then outlive its age by as much, as can one committed after a reader took [now].
     */
    private fun young(stamp: Stamp, now: Instant) =
        java.time.Duration.between(stamp.fetched, now).toMillis() in -java.time.Duration.ofDays(1).toMillis() until stamp.maxAge.inWholeMilliseconds

    companion object {
        private const val COPY_FILE = "copy.json"

        /**
         * Replaces [file] whole: a reader sees the old file or the new one, and a fetch cut off leaves
         * the old. The new one is on disk before it takes the name, so a power loss can't leave a
         * torn body that [hasBody] counts as here.
         */
        fun write(file: File, data: ByteArray) = write(file) { it.write(data) }

        /**
         * [write], with what [fill] writes. One that throws leaves the old file and no temporary one.
         * The temporary file's name starts with the file's own, so [sweep] takes a record's under its store's lock.
         */
        internal fun write(file: File, fill: (FileOutputStream) -> Unit) {
            file.parentFile?.mkdirs()
            val temporary = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.new")
            try {
                FileOutputStream(temporary).use {
                    fill(it)
                    it.fd.sync()
                }
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                temporary.delete()
            }
        }

        /**
         * Deletes the temporary files a [write] the process died in left in [directory], those whose
         * name starts with [prefix]. Only where nothing writes there yet, as a store loads at launch.
         */
        fun sweepTemporaries(directory: File, prefix: String = "") {
            directory.listFiles { file -> file.name.startsWith(prefix) && file.name.endsWith(".new") }?.forEach { it.delete() }
        }

        /** What a file is sealed under: its store and its own name, so it opens only in its own place. */
        private fun sealedName(directory: File, name: String) = "${directory.name}/$name"

        /**
         * A copy not refreshed for this long is deleted: a guest removed while away loses it even if
         * their phone never hears of it. Its manifest may set less ([CopyManifest.maxAge]), never more.
         */
        val maxAge = 30.days

        /** The phone's copies, once [start] has set them up at launch. */
        lateinit var shared: CopyStore
            internal set

        fun start(context: Context) {
            shared = CopyStore(File(context.noBackupFilesDir, "Ovenlight/copies"), KeystoreSeal(context.getSystemService(KeyguardManager::class.java)))
        }
    }
}
