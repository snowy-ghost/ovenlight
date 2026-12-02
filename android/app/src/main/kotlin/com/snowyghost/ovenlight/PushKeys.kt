package com.snowyghost.ovenlight

import android.security.keystore.KeyPermanentlyInvalidatedException
import com.snowyghost.ovenlight.core.Core
import java.io.File
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.util.Base64
import javax.crypto.AEADBadTagException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Pilot Light's sealing, the connector's own code in the Go core (android/core/seal.go). An
 * interface only so the JVM tests can stand in for it: the core loads only on a phone, and
 * android/core's own tests open the connector's vectors through it. None of it needs the core
 * started, so a wake can call it in a process that has just begun.
 */
interface Sealing {
    /** A new push key's private half, 32 bytes. */
    fun newPushKey(): ByteArray

    fun publicKey(privateKey: ByteArray): ByteArray

    /** The name of this phone's manifest for an app on the relay, from its push key's public half. */
    fun slotName(publicKey: ByteArray): String

    /** A notification as the relay carried it (standard base64), opened with an app's push key: its JSON. Throws for one sealed to another key. */
    fun openPush(privateKey: ByteArray, sealed: String): ByteArray

    /** [plain] sealed to [publicKey] as a connector seals a notification, in standard base64. */
    fun sealPush(publicKey: ByteArray, plain: ByteArray): String

    /** A manifest object, or a wake's record, opened with the app's push key: its JSON. Throws for one sealed to another key. */
    fun openManifest(privateKey: ByteArray, sealed: ByteArray): ByteArray

    /** A body object opened with its entry's 32-byte key. Throws for one that doesn't check. */
    fun openBody(key: ByteArray, sealed: ByteArray): ByteArray

    /** The name of an invite's starter copy on the relay, from its KeyHash (the SHA-256 of the link's key) and the app's host. */
    fun starterName(keyHash: ByteArray, host: String): String

    /** The key that opens that starter. */
    fun starterKey(keyHash: ByteArray, host: String): ByteArray

    /** A starter opened with its key, only when [signingKey] (the link's, 32 bytes) signed it: its manifest's JSON. Throws otherwise. */
    fun openStarter(key: ByteArray, signingKey: ByteArray, sealed: ByteArray): ByteArray

    /** The Go core's. */
    object GoCore : Sealing {
        override fun newPushKey(): ByteArray = Core.newPushKey()

        override fun publicKey(privateKey: ByteArray): ByteArray = Core.publicKey(privateKey)

        override fun slotName(publicKey: ByteArray): String = Core.slotName(publicKey)

        override fun openPush(privateKey: ByteArray, sealed: String): ByteArray = Core.openPush(privateKey, sealed)

        override fun sealPush(publicKey: ByteArray, plain: ByteArray): String = Core.sealPush(publicKey, plain)

        override fun openManifest(privateKey: ByteArray, sealed: ByteArray): ByteArray = Core.openManifest(privateKey, sealed)

        override fun openBody(key: ByteArray, sealed: ByteArray): ByteArray = Core.openBody(key, sealed)

        override fun starterName(keyHash: ByteArray, host: String): String = Core.starterName(keyHash, host)

        override fun starterKey(keyHash: ByteArray, host: String): ByteArray = Core.starterKey(keyHash, host)

        override fun openStarter(key: ByteArray, signingKey: ByteArray, sealed: ByteArray): ByteArray = Core.openStarter(key, signingKey, sealed)
    }
}

/**
 * This phone's push keys for Pilot Light: one X25519 key for each app, made by the Go core, so a
 * connector, which gets only its own app's public key, can seal only what opens as that app
 * (PushKeys.swift says why one key for every app won't do). The private halves live in one file
 * in noBackupFilesDir, each sealed by [seal] under its host: no backup brings them to another
 * phone, which makes and registers its own. Never logged.
 */
class PushKeys(private val file: File, private val seal: CopySeal, private val sealing: Sealing, launch: String = THIS_LAUNCH) {
    private val refusals = Refusals(File("${file.path}.refused"), launch)

    class AppKey(val host: String, val owner: Boolean, val key: ByteArray)

    /**
     * Runs as the keys of [hosts] are found broken for good, before any takes their place, so
     * their apps' copies go (MailboxRefresh.lost): nothing sealed to a broken key opens again,
     * so no revocation could reach a copy that hung on it. Any thread, with these keys held.
     */
    @Volatile var lost: (hosts: Set<String>) -> Unit = {}

    /** A key as the file keeps it: sealed, in standard base64. */
    @Serializable
    private class Saved(val owner: Boolean, val key: String)

    /**
     * The app's key, which the app makes and keeps on first use ([create]). [owner]: the owner's
     * own app, whose connector's Offline Alert opens with it. Null while one can't be kept, as
     * while Keystore refuses or the file can't be written, and while the saved one won't open
     * just now: what needs it waits for the next try. Only a key that's broken is replaced: one
     * its key never sealed, a Keystore key that's gone or invalid for good, or one Keystore
     * refuses for good ([Refusals]), as a key blob KeyMint refuses after a firmware update. A
     * broken key's copies go as it's found ([lost]), and the key with them, so it's found once.
     */
    @Synchronized
    fun key(host: String, owner: Boolean, create: Boolean): ByteArray? {
        val name = Discovery.normalizedHost(host)
        val saved = read() ?: return null
        saved[name]?.let { found ->
            // A refusal that may pass waits for the next try: a new key would leave what was sealed to this one unopened.
            val key = try {
                open(name, found)
            } catch (e: Exception) {
                if (!e.broken()) return null
                lost(setOf(name))
                if (!create) runCatching { write(saved - name) }
                null
            }
            if (key != null) {
                if (found.owner != owner) runCatching { write(saved + (name to Saved(owner, found.key))) }
                return key
            }
        }
        return if (create) made(saved, name, owner) else null
    }

    /** Whether a key is saved for [host], whether or not it opens just now. */
    @Synchronized
    fun has(host: String): Boolean = read()?.containsKey(Discovery.normalizedHost(host)) == true

    /** A new key for [host] in place of the one it had, in one write, so it's never without one: null while one can't be kept, and the old one stays. */
    @Synchronized
    fun replace(host: String, owner: Boolean): ByteArray? = made(read() ?: return null, Discovery.normalizedHost(host), owner)

    private fun made(saved: Map<String, Saved>, name: String, owner: Boolean): ByteArray? = runCatching {
        val key = sealing.newPushKey()
        write(saved + (name to Saved(owner, Base64.getEncoder().encodeToString(sealed(key, name)))))
        key
    }.getOrNull()

    /** Every app's key, for a notification or a wake's record to be tried with, and for the keys of apps gone to be found and forgotten (see PushRegistration). */
    @Synchronized
    fun all(): List<AppKey> = read().orEmpty().mapNotNull { (host, saved) -> opened(host, saved)?.let { AppKey(host, saved.owner, it) } }

    /**
     * The keys of [hosts] that open, or null unless the file reads and none of them won't open
     * just now: what's counted from them leaves out none that will open later. One that's broken
     * is left out, as nothing sealed to it opens here.
     */
    @Synchronized
    fun keysOf(hosts: Set<String>): List<AppKey>? = opening((read() ?: return null).filterKeys { it in hosts })

    /**
     * The mailbox slot of every key, as [keysOf] reads them, so a key that won't open just now
     * keeps its ledger record. One that's broken leaves, and its record goes with those of keys
     * that are gone: nothing sealed to it opens here.
     */
    @Synchronized
    fun slots(): Set<String>? = opening(read() ?: return null)?.map { sealing.slotName(sealing.publicKey(it.key)) }?.toSet()

    /** The keys of [saved] that open, leaving out those that are broken, or null when one won't open just now. */
    private fun opening(saved: Map<String, Saved>): List<AppKey>? = saved.mapNotNull { (host, found) ->
        try {
            AppKey(host, found.owner, open(host, found))
        } catch (e: Exception) {
            if (e.broken()) null else return null
        }
    }

    /** The public half, as connectors take it: its raw 32 bytes in standard base64. */
    fun publicKey(key: ByteArray): String = Base64.getEncoder().encodeToString(sealing.publicKey(key))

    /**
     * An app removed from Ovenlight: what its connector still seals no longer opens. While the
     * file can't be written, the key stays for the next launch's sweep (see PushRegistration).
     * True when a key went.
     */
    @Synchronized
    fun delete(host: String): Boolean {
        val saved = read() ?: return false
        val name = Discovery.normalizedHost(host)
        return name in saved && runCatching { write(saved - name) }.isSuccess
    }

    /**
     * This phone's binding at the relay (see PushRegistration.syncGrants), sealed as the keys
     * are, in its own file beside them, so no backup takes it, and an uninstall takes it with the
     * Keystore key it's sealed under: a new install has none, and claims afresh.
     */
    @Serializable
    data class Binding(
        /** This phone's address, as the binding was last brought up to date for it. */
        val to: String?,
        /** The secret this phone made for its claim of [to], once the relay took it: null while unbound. */
        val secret: String? = null,
        /** The relay's last seq. */
        val seq: Long = 0,
        /** The grant hashes in the set the relay last confirmed. */
        val grants: List<String> = emptyList(),
        /** When the relay last confirmed them, in milliseconds since 1970. */
        val confirmed: Long = 0,
        /** The relay's last challenge for [to] while unbound, and when it came, answered again while it's fresh. */
        val challenge: String? = null,
        val challenged: Long = 0,
        /** The addresses this phone had before, each with its secret, until a DELETE reaches the relay. */
        val retired: List<Retired> = emptyList(),
        /** The relay's ticket for [secret], from its last 200, sent back beside it: the relay counts a PUT that carries it on limits of its own, and one without it as before. */
        val ticket: String? = null,
    )

    @Serializable
    data class Retired(val to: String, val secret: String)

    private val bindingFile = File(file.absoluteFile.parentFile, "push-binding.json")

    /**
     * The binding, or null for none, as for one its key never sealed. A failure while it's there
     * but won't open just now, or the file can't be read, so nothing is taken from it.
     */
    @Synchronized
    fun binding(): Result<Binding?> = runCatching {
        if (!bindingFile.exists()) return@runCatching null
        try {
            // A seq outside the relay's goes back to 0, and the relay's 409 answers with its own.
            json.decodeFromString<Binding>(unsealed(bindingFile.readBytes(), BINDING).decodeToString()).let { if (it.seq in PushRegistration.SEQS) it else it.copy(seq = 0) }
        } catch (e: Exception) {
            // One that doesn't parse is broken too: an IllegalArgumentException.
            if (e.broken()) null else throw e
        }
    }

    /** Keeps [binding] in place of the one before. False when it couldn't be kept. */
    @Synchronized
    fun bind(binding: Binding): Boolean = runCatching { CopyStore.write(bindingFile, sealed(json.encodeToString(binding).toByteArray(), BINDING)) }.isSuccess

    private fun open(host: String, saved: Saved): ByteArray = unsealed(Base64.getDecoder().decode(saved.key), host)

    private fun unsealed(sealed: ByteArray, name: String): ByteArray = seal.open(sealed, name).also { refusals.worked() }

    /** Broken for good: sealed under another key, one that's gone or invalid, or one Keystore refuses for good ([Refusals]). */
    private fun Exception.broken(): Boolean = this is AEADBadTagException || this is MissingKeyException || this is KeyPermanentlyInvalidatedException ||
        this is IllegalArgumentException || (this is InvalidKeyException && refusals.broken(this))

    private fun opened(host: String, saved: Saved): ByteArray? = runCatching { open(host, saved) }.getOrNull()

    /**
     * [key] sealed under [host]. A key refused twice, and not by a refusal that may pass
     * ([Refusals]), is missing (as before the first key) or broken for good, so a new one
     * takes its place: the keys sealed under the old one open no more, so every app with one
     * loses its copies first ([lost]), and makes and registers a new key as it would a first.
     */
    private fun sealed(key: ByteArray, host: String): ByteArray {
        repeat(2) { tries ->
            try {
                return seal.seal(key, host).also { refusals.worked() }
            } catch (refusal: GeneralSecurityException) {
                if (tries == 1 && !refusals.broken(refusal)) throw refusal
            }
        }
        read()?.keys?.takeIf { it.isNotEmpty() }?.let(lost)
        seal.newKey()
        return seal.seal(key, host).also { refusals.worked() }
    }

    /**
     * The file's keys, or null when it's there but can't be read: nothing is written over it then,
     * which would lose every key it holds, so no key is made or deleted until it reads.
     */
    private fun read(): Map<String, Saved>? =
        runCatching { if (file.exists()) json.decodeFromString<Map<String, Saved>>(file.readText()) else emptyMap() }.getOrNull()

    private fun write(saved: Map<String, Saved>) = CopyStore.write(file, json.encodeToString(saved).toByteArray())

    companion object {
        /**
         * This phone's own key, which only the test notification Pilot Light sends after a purchase
         * is sealed to: never an app's host. The sweep of apps' keys passes it by, and it goes once
         * this phone holds no purchase (PilotLightStore.cameToFront).
         */
        const val SELF_HOST = "self"

        /** What the binding is sealed under: no host has a space. */
        private const val BINDING = "relay binding"
        private val json = Json { ignoreUnknownKeys = true }
    }
}
