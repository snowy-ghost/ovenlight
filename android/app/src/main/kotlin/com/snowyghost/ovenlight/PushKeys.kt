package com.snowyghost.ovenlight

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.snowyghost.ovenlight.core.Core
import java.io.File
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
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
 * The push keys' seal: an AES-256 key in Android Keystore with no lock limit, so a locked phone
 * that has been unlocked since it started can open a wake's revocation, as iPhone's keys are
 * readable after the first unlock. Keystore holds no X25519 key below Android 13, so the push
 * keys are sealed under this one instead.
 */
class KeystorePushSeal : CopySeal {
    override fun seal(plain: ByteArray, name: String): ByteArray =
        CopySeal.sealed(Cipher.getInstance(KeySeal.TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }, plain, name)

    override fun open(sealed: ByteArray, name: String): ByteArray =
        CopySeal.opened({ Cipher.getInstance(KeySeal.TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key(), it) } }, sealed, name)

    override val isLocked: Boolean get() = false

    override fun newKey() {
        // Never setUnlockedDeviceRequired: see the class.
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
    }

    private fun key(): SecretKey =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(ALIAS, null) as? SecretKey ?: throw InvalidKeyException("no key")

    private companion object {
        const val ALIAS = "pilot-light-push-keys"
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

    /** The app's key, which the app makes and keeps on first use ([create]). [owner]: the owner's own app, whose connector's sleep alert opens with it. */
    @Synchronized
    fun key(host: String, owner: Boolean, create: Boolean): ByteArray? {
        val name = Discovery.normalizedHost(host)
        val saved = read() ?: return null
        saved[name]?.let { found ->
            opened(name, found)?.let { key ->
                if (found.owner != owner) write(saved + (name to Saved(owner, found.key)))
                return key
            }
        }
        if (!create) return null
        val key = sealing.newPushKey()
        write(saved + (name to Saved(owner, Base64.getEncoder().encodeToString(sealed(key, name)))))
        return key
    }

    /** Every app's key, for a notification or a wake's record to be tried with, and for the keys of apps gone to be found and forgotten (see PushRegistration). */
    @Synchronized
    fun all(): List<AppKey> = read().orEmpty().mapNotNull { (host, saved) -> opened(host, saved)?.let { AppKey(host, saved.owner, it) } }

    /** The public half, as connectors take it: its raw 32 bytes in standard base64. */
    fun publicKey(key: ByteArray): String = Base64.getEncoder().encodeToString(sealing.publicKey(key))

    /** An app removed from Ovenlight: what its connector still seals no longer opens. */
    @Synchronized
    fun delete(host: String) {
        val saved = read() ?: return
        val name = Discovery.normalizedHost(host)
        if (name in saved) write(saved - name)
    }

    private fun opened(host: String, saved: Saved): ByteArray? = runCatching { seal.open(Base64.getDecoder().decode(saved.key), host) }.getOrNull()

    /**
     * [key] sealed under [host]. A key refused twice is missing (as before the first key) or
     * broken for good, so a new one takes its place: the keys sealed under the old one open no
     * more, and each app makes and registers a new key as it would a first.
     */
    private fun sealed(key: ByteArray, host: String): ByteArray {
        repeat(2) {
            try {
                return seal.seal(key, host)
            } catch (_: GeneralSecurityException) {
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
        /** This phone's own key, which only the test notification Pilot Light sends after a purchase is sealed to: never an app's host. */
        const val SELF_HOST = "self"
        private val json = Json { ignoreUnknownKeys = true }
    }
}
