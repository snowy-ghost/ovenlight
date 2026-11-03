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
class PushKeys(private val file: File, private val seal: CopySeal, private val sealing: Sealing) {
    class AppKey(val host: String, val owner: Boolean, val key: ByteArray)

    /** A key as the file keeps it: sealed, in standard base64. */
    @Serializable
    private class Saved(val owner: Boolean, val key: String)

    /**
     * The app's key, which the app makes and keeps on first use ([create]). [owner]: the owner's
     * own app, whose connector's sleep alert opens with it. Null while one can't be kept, as
     * while Keystore refuses or the file can't be written, and while the saved one won't open
     * just now: what needs it waits for the next try. Only a key that's broken is replaced: one
     * its key never sealed, a Keystore key that's gone or invalid for good, or one Keystore
     * refuses without saying the refusal may pass, as a key blob KeyMint refuses for good.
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
                val broken = e is AEADBadTagException || e is MissingKeyException || e is KeyPermanentlyInvalidatedException ||
                    e is IllegalArgumentException || (e is InvalidKeyException && !e.mayPass())
                if (broken) null else return null
            }
            if (key != null) {
                if (found.owner != owner) runCatching { write(saved + (name to Saved(owner, found.key))) }
                return key
            }
        }
        if (!create) return null
        return runCatching {
            val key = sealing.newPushKey()
            write(saved + (name to Saved(owner, Base64.getEncoder().encodeToString(sealed(key, name)))))
            key
        }.getOrNull()
    }

    /** Every app's key, for a notification or a wake's record to be tried with, and for the keys of apps gone to be found and forgotten (see PushRegistration). */
    @Synchronized
    fun all(): List<AppKey> = read().orEmpty().mapNotNull { (host, saved) -> opened(host, saved)?.let { AppKey(host, saved.owner, it) } }

    /** The mailbox slot of every key, or null unless each one opens, so a key that won't open just now keeps its ledger record. */
    @Synchronized
    fun slots(): Set<String>? {
        val saved = read() ?: return null
        return saved.map { (host, found) -> opened(host, found) ?: return null }.map { sealing.slotName(sealing.publicKey(it)) }.toSet()
    }

    /** The public half, as connectors take it: its raw 32 bytes in standard base64. */
    fun publicKey(key: ByteArray): String = Base64.getEncoder().encodeToString(sealing.publicKey(key))

    /**
     * An app removed from Ovenlight: what its connector still seals no longer opens. While the
     * file can't be written, the key stays for the next launch's sweep (see PushRegistration).
     */
    @Synchronized
    fun delete(host: String) {
        val saved = read() ?: return
        val name = Discovery.normalizedHost(host)
        if (name in saved) runCatching { write(saved - name) }
    }

    /**
     * This phone's binding at the relay: the address it claimed, the secret it made for that
     * claim, the relay's last seq, and the grant hashes in the set the relay last confirmed
     * (see PushRegistration.syncGrants). It's sealed as the keys are, in its own file beside
     * them, so no backup takes it, and an uninstall takes it with the Keystore key it's sealed
     * under: a new install has none, and claims afresh.
     */
    @Serializable
    data class Binding(val to: String, val secret: String, val seq: Long, val grants: List<String>)

    private val bindingFile = File(file.absoluteFile.parentFile, "push-binding.json")

    /** The binding, or null for none, as while it won't open: the next claim makes a new one. */
    @Synchronized
    fun binding(): Binding? = runCatching {
        if (bindingFile.exists()) json.decodeFromString<Binding>(seal.open(bindingFile.readBytes(), BINDING).decodeToString()) else null
    }.getOrNull()

    /** Keeps [binding] in place of the one before, or keeps none for null. False when it couldn't be kept. */
    @Synchronized
    fun bind(binding: Binding?): Boolean = runCatching {
        if (binding == null) {
            if (bindingFile.exists() && !bindingFile.delete()) error("not deleted")
        } else {
            CopyStore.write(bindingFile, sealed(json.encodeToString(binding).toByteArray(), BINDING))
        }
    }.isSuccess

    private fun open(host: String, saved: Saved): ByteArray = seal.open(Base64.getDecoder().decode(saved.key), host)

    private fun opened(host: String, saved: Saved): ByteArray? = runCatching { open(host, saved) }.getOrNull()

    /**
     * [key] sealed under [host]. A key refused twice, and not with Keystore's word that the
     * refusal may pass, is missing (as before the first key) or broken for good, so a new one
     * takes its place: the keys sealed under the old one open no more, and each app makes and
     * registers a new key as it would a first.
     */
    private fun sealed(key: ByteArray, host: String): ByteArray {
        repeat(2) { tries ->
            try {
                return seal.seal(key, host)
            } catch (refusal: GeneralSecurityException) {
                if (tries == 1 && refusal.mayPass()) throw refusal
            }
        }
        seal.newKey()
        return seal.seal(key, host)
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
